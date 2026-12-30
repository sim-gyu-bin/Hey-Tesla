package com.heytesla.app

import android.Manifest
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.app.KeyguardManager
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.voice.VoiceInteractionService
import com.heytesla.app.app.SessionPolicy
import com.heytesla.app.diagnostics.SpeechTrialSummary
import com.heytesla.app.fleet.FleetAuthStatus
import com.heytesla.app.fleet.FleetCommandResult
import com.heytesla.app.fleet.FleetConfig
import com.heytesla.app.fleet.FleetConfigStatus
import com.heytesla.app.fleet.FleetConfigStore
import com.heytesla.app.fleet.FleetFrunkController
import com.heytesla.app.fleet.FleetMetric
import com.heytesla.app.fleet.FleetOAuthClient
import com.heytesla.app.fleet.FleetSessionCacheStore
import com.heytesla.app.fleet.FleetStage
import com.heytesla.app.fleet.FleetState
import com.heytesla.app.fleet.FleetTokenResult
import com.heytesla.app.fleet.FleetTokenStore
import com.heytesla.app.fleet.FleetUsageMeter
import com.heytesla.app.fleet.PreferencesFleetUsageStore
import com.heytesla.app.fleet.FleetVehicleSnapshot
import com.heytesla.app.fleet.FleetVirtualKeyStore
import com.heytesla.app.fleet.FleetImportedKeyStore
import com.heytesla.app.fleet.PartnerRegistrationResult
import com.heytesla.app.fleet.VehicleCommandIntent
import com.heytesla.app.fleet.FleetDiagnosticOutcome
import com.heytesla.app.fleet.extractGrantedScopes
import com.heytesla.app.fleet.safeFleetReason
import com.heytesla.app.logging.FIELD_LOG_RELATIVE_PATH
import com.heytesla.app.logging.FieldEventSink
import com.heytesla.app.logging.FieldLogStatus
import com.heytesla.app.logging.FieldRecord
import com.heytesla.app.logging.FieldStateKeys
import com.heytesla.app.logging.ProductVoiceDiagnosticJson
import com.heytesla.app.vehicle.ble.BleAttempt
import com.heytesla.app.vehicle.ble.TeslaBleKeyStore
import com.heytesla.app.vehicle.ble.oneShotFrunk
import com.heytesla.app.fleet.FrunkRoute
import com.heytesla.app.proximity.BluetoothAclReceiver
import com.heytesla.app.proximity.GattConnectionInspector
import com.heytesla.app.proximity.GattSnapshot
import com.heytesla.app.proximity.ProximityAction
import com.heytesla.app.proximity.ProximityCoordinator
import com.heytesla.app.proximity.ProximityGuardService
import com.heytesla.app.proximity.GuardRestoreAction
import com.heytesla.app.proximity.guardRestoreAction
import com.heytesla.app.proximity.ProximitySignal
import com.heytesla.app.proximity.ProximitySignalKind
import com.heytesla.app.proximity.ProximitySignalSource
import com.heytesla.app.proximity.ProximityState
import com.heytesla.app.proximity.TeslaNotificationListener
import com.heytesla.app.speech.SpeechCommandPhraseSet
import com.heytesla.app.speech.product.OpenAiKey
import com.heytesla.app.speech.product.OpenAiKeyStatus
import com.heytesla.app.speech.product.OpenAiKeyStore
import com.heytesla.app.speech.product.ProductHapticPreference
import com.heytesla.app.speech.product.ProductTranscription
import com.heytesla.app.speech.product.ProductVoiceCompletion
import com.heytesla.app.speech.product.ProductVoiceDiagnostic
import com.heytesla.app.speech.product.ProductVoiceHaptics
import com.heytesla.app.speech.product.ProductVoiceKeySource
import com.heytesla.app.speech.product.ProductVoiceModels
import com.heytesla.app.speech.product.ProductVoicePreload
import com.heytesla.app.speech.product.ProductVoiceSession
import com.heytesla.app.speech.product.ProductVoiceStage
import com.heytesla.app.speech.product.ProductVoiceState
import com.heytesla.app.speech.product.ProductVoiceTranscriptReadResult
import com.heytesla.app.speech.product.ProductVoiceTranscriptRecord
import com.heytesla.app.speech.product.ProductVoiceTranscriptStore
import com.heytesla.app.speech.product.ProductVoiceTranscriptWriteResult
import com.heytesla.app.speech.product.ProductVoiceTranscriptWriter
import com.heytesla.app.speech.product.ProductWakeWordPreference
import com.heytesla.app.speech.product.WakeWordState
import com.heytesla.app.speech.product.reader
import com.heytesla.app.vehicle.frunk.FrunkVoiceRecognition
import com.heytesla.app.vehicle.frunk.FrunkVoiceRecognitionResult
import com.heytesla.app.vehicle.key.VehicleVinController
import com.heytesla.app.vehicle.key.VehicleVinState
import com.heytesla.app.vehicle.key.VehicleVinStatus
import com.heytesla.app.vehicle.key.VehicleVinStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** USER_REQUESTED는 최근 앱 제거와 강제 중지를 구별하지 못한다. 패키지 강제 중지는 OS가 통제한다. */
internal fun serviceActivationRequiresExplicitStart(
    previousExitReason: Int?,
    previousExitWallMs: Long?,
    lastUserEnabledWallMs: Long,
): Boolean = previousExitReason == ApplicationExitInfo.REASON_USER_STOPPED &&
    (previousExitWallMs ?: 0L) >= lastUserEnabledWallMs

/** 기존 사용자 ON/OFF 저장 키를 유지한다. 차량 키·VIN·이전 근접·명령은 저장하지 않는다. */
internal class ServiceActivationPreference(context: Context, name: String) {
    private val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    fun enabled(): Boolean = preferences.getBoolean("enabled", false)
    fun lastUserEnabledWallMs(): Long = preferences.getLong("last_user_enabled_wall_ms", 0L)
    fun setEnabled(enabled: Boolean, userInitiated: Boolean = true): Boolean {
        val edit = preferences.edit().putBoolean("enabled", enabled)
        if (enabled && userInitiated) edit.putLong("last_user_enabled_wall_ms", System.currentTimeMillis())
        return edit.commit()
    }
}

class DiagnosticApp : Application() {
    // DataStore는 같은 파일에 프로세스당 한 인스턴스만 허용한다.
    private val hapticPreferences = mutableMapOf<String, ProductHapticPreference>()
    internal fun hapticPreference(name: String) = hapticPreferences.getOrPut(name) {
        ProductHapticPreference(this, name)
    }

    private val wakeWords = mutableMapOf<String, ProductWakeWordPreference>()
    @Synchronized
    internal fun wakeWordPreference(name: String) = wakeWords.getOrPut(name) {
        ProductWakeWordPreference.create(this, name)
    }

    lateinit var runtime: DiagnosticRuntime
        private set

    override fun onCreate() {
        super.onCreate()
        runtime = DiagnosticRuntime(this)
    }
}

data class DiagnosticState(
    val serviceEnabled: Boolean = false,
    val serviceActive: Boolean = false,
    val serviceStopReason: String? = null,
    val bluetooth: Boolean = false,
    val assistant: Boolean = false,
    val microphonePermission: Boolean = false,
    val bluetoothPermission: Boolean = false,
    val bluetoothScanPermission: Boolean = false,
    val notificationPermission: Boolean = false,
    val notificationListenerGranted: Boolean = false,
    val networkValidated: Boolean = false,
    val previousExitReason: Int? = null,
    val previousExitWallMs: Long? = null,
    val session: String = "대기",
    val sessionId: Long? = null,
    val deadline: Long? = null,
    val samples: Long = 0,
    val rms: Double = 0.0,
    val silenced: Boolean? = null,
    val stopReason: String = "PROCESS_START_OFF",
    val speechDiagnosticActive: Boolean = false,
    val events: List<String> = emptyList(),
    val vehicleVin: VehicleVinState = VehicleVinState(),
    val fieldLog: FieldLogStatus = FieldLogStatus(),
    val proximity: ProximityState = ProximityState(),
    val fleet: FleetState = FleetState(),
    val diagnosticSnapshot: FleetVehicleSnapshot? = null,
    val diagnosticQueryRunning: Boolean = false,
    val diagnosticQueryError: String? = null,
    val productVoiceConsent: Boolean = false,
    val productVoiceConsentSaveFailed: Boolean = false,
    val productHapticsEnabled: Boolean = true,
    val productHapticsPending: Boolean = true,
    val productHapticsPreferenceFailed: Boolean = false,
    val wakeWord: WakeWordState = WakeWordState(),
    val openAiKeyStatus: OpenAiKeyStatus = OpenAiKeyStatus.CHECKING,
    val openAiKeyWriteFailed: Boolean = false,
    val productTranscriptSavedCount: Int = 0,
    val productTranscriptWriteFailure: String? = null,
    val productVoiceResults: List<ProductVoiceTranscriptRecord> = emptyList(),
    val productVoiceResultsLoading: Boolean = false,
    val productVoiceResultsReadFailure: String? = null,
    val productVoiceRecognitionOutcome: String? = null,
    val productVoice: ProductVoiceState = ProductVoiceState(),
)

class DiagnosticRuntime private constructor(
    private val app: DiagnosticApp,
    vehicleVinStore: VehicleVinStore,
    fieldLogFile: File,
    fieldMarkerName: String,
    productTranscriptRoot: File,
    productTranscriptExecutor: Executor?,
    private val productTranscriptReadiness: ((Long) -> String?)?,
    private val productionStores: Boolean,
) {
    constructor(app: DiagnosticApp) : this(
        app = app,
        vehicleVinStore = VehicleVinStore(app),
        fieldLogFile = File(app.noBackupFilesDir, FIELD_LOG_RELATIVE_PATH),
        fieldMarkerName = "ble_field_run",
        productTranscriptRoot = File(app.noBackupFilesDir.canonicalFile, "product-voice-transcripts"),
        productTranscriptExecutor = null,
        productTranscriptReadiness = null,
        productionStores = true,
    )

    /** 계측 테스트 전용 격리 생성자. 생산 VIN·키·Fleet 설정·로그·설정을 건드리지 않는다. */
    internal constructor(
        app: DiagnosticApp,
        vehicleVinStore: VehicleVinStore,
        fieldMarkerName: String = "vehicle_vin_runtime_test_${UUID.randomUUID()}",
        productTranscriptRoot: File = File(
            app.noBackupFilesDir.canonicalFile,
            "product-voice-transcripts-test-${UUID.randomUUID()}",
        ),
        productTranscriptExecutor: Executor? = null,
        productTranscriptReadiness: ((Long) -> String?)? = null,
    ) : this(
        app = app,
        vehicleVinStore = vehicleVinStore,
        fieldLogFile = File(app.noBackupFilesDir, "vehicle-vin-tests/runtime-${UUID.randomUUID()}/events-v2.jsonl"),
        fieldMarkerName = fieldMarkerName,
        productTranscriptRoot = productTranscriptRoot,
        productTranscriptExecutor = productTranscriptExecutor,
        productTranscriptReadiness = productTranscriptReadiness,
        productionStores = false,
    )

    val handler = Handler(Looper.getMainLooper())
    val policy = SessionPolicy()
    private val mutable = MutableStateFlow(DiagnosticState())
    val state = mutable.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val fieldMarker = app.getSharedPreferences(fieldMarkerName, Context.MODE_PRIVATE)
    private val activationPreference = ServiceActivationPreference(app, "${fieldMarkerName}_activation")
    private val hapticPreference = app.hapticPreference(fieldMarkerName)
    private val wakeWordPreference = app.wakeWordPreference(fieldMarkerName)
    private val voiceKeys = if (productionStores) OpenAiKeyStore(app) else null
    private val fleetVirtualKeyStore = FleetVirtualKeyStore(if (productionStores) FleetImportedKeyStore(app) else null)
    private val fleetConfigStore = if (productionStores) FleetConfigStore(app) else null
    private val fleetTokenStore = if (productionStores) FleetTokenStore(app) else null
    private val fleetSessionCacheStore = if (productionStores) FleetSessionCacheStore(app) else null
    private val fleetUsage = FleetUsageMeter(if (productionStores) PreferencesFleetUsageStore(app) else null)
    private val sharedHttpClient = FleetFrunkController.defaultHttpClient()
    private val fleetOAuthClient = fleetTokenStore?.let { store ->
        FleetOAuthClient(store, sharedHttpClient, onRefreshedScopes = { scopes ->
            scope.launch {
                update { state ->
                    if (state.fleet.authStatus != FleetAuthStatus.SIGNED_IN) state
                    else state.copy(fleet = state.fleet.copy(grantedScopes = scopes))
                }
            }
        })
    }
    private val fleetController = if (fleetOAuthClient != null && fleetSessionCacheStore != null) {
        FleetFrunkController(
            virtualKeyStore = fleetVirtualKeyStore,
            oauthClient = fleetOAuthClient,
            sessionCacheStore = fleetSessionCacheStore,
            isNetworkValidated = { FleetFrunkController.isNetworkValidated(app) },
            nowMs = ::now,
            onMetric = ::recordFleetMetric,
            onStage = ::onFleetStageChanged,
            sharedHttpClient = sharedHttpClient,
            usageMeter = fleetUsage,
            onUsageChanged = { usage -> update { it.copy(fleet = it.fleet.copy(usage = usage)) } },
        )
    } else null

    @Volatile private var cachedFleetConfig: FleetConfig? = null
    @Volatile private var approachGeneration = 0L

    private val proximityCoordinator = ProximityCoordinator()
    private var notificationListenerConnected = false
    private var lastGattCount = 0
    private val aclReceiver = BluetoothAclReceiver()

    private data class ProductVoiceLease(
        val id: Long,
        val vin: String,
        val phrases: SpeechCommandPhraseSet,
        val preload: ProductVoicePreload,
        val keyStatus: OpenAiKeyStatus,
        var service: ProductMicrophoneService? = null,
        var sealed: Boolean = false,
        var utterance: Long = 0,
    )

    private var nextProductVoiceId = 0L
    private var productVoiceLease: ProductVoiceLease? = null
    private var fleetCommandRunning = false
    private var restoreSuppressedReason: String? = null
    private var guardService: ProximityGuardService? = null
    private var guardStartPending = false
    private var explicitStartPending = false

    internal val productHaptics = ProductVoiceHaptics(
        { state.value.productHapticsEnabled && !state.value.productHapticsPending },
        ProductVoiceHaptics.AndroidDriver(app),
    )

    private val productTranscriptStore = ProductVoiceTranscriptStore(productTranscriptRoot)
    private val productTranscriptIo = productTranscriptExecutor ?: Executors.newSingleThreadExecutor { task ->
        Thread(task, "product-transcript-io").apply { isDaemon = true }
    }
    private val productTranscriptWriter = ProductVoiceTranscriptWriter(
        productTranscriptStore,
        ::productTranscriptWritten,
        executor = productTranscriptIo,
    )

    var assistant: AssistantService? = null
    var microphone: MicrophoneService? = null
    var activityVisible = false
    private var speechDiagnosticCancel: (() -> Unit)? = null
    private var speechDiagnosticId: Long? = null
    internal var diagnosticCleanupUncertain = false
        private set

    private val vehicleVinController = VehicleVinController(
        vehicleVinStore,
        scope,
        ::vehicleVinWorkBlockedReason,
    ) { value ->
        val restored = state.value.vehicleVin.status == VehicleVinStatus.LOADING &&
            value.status != VehicleVinStatus.LOADING
        update { it.copy(vehicleVin = value) }
        if (restored) postRestoreWhenLoaded()
    }

    private val fieldLog = FieldEventSink(fieldLogFile)
    private val processId = UUID.randomUUID().toString()
    @Volatile private var trialId: String? = null
    private val appVersion = try {
        app.packageManager.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(0L))
            .versionName ?: "unknown"
    } catch (_: Exception) {
        "unknown"
    }

    private val readinessReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refresh()
            if (intent?.action == android.app.UiModeManager.ACTION_ENTER_CAR_MODE) {
                endProximity()
            }
            if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                event("BLUETOOTH_STATE_CHANGED")
            }
        }
    }

    init {
        val consent = try { fieldMarker.getBoolean("product_voice_consent", false) } catch (_: Exception) { false }
        update { it.copy(productVoiceConsent = consent) }
        scope.launch {
            val status = withContext(Dispatchers.IO) { voiceKeys?.status() ?: OpenAiKeyStatus.ABSENT }
            update { it.copy(openAiKeyStatus = status) }
        }
        scope.launch {
            val restored = withContext(Dispatchers.IO) { wakeWordPreference.restore() }
            update { it.copy(wakeWord = restored) }
        }
        restoreFleetState()
        loadOrSaveHaptics()
        restoreProductVoiceResults()
        vehicleVinController.restore()

        app.registerReceiver(
            readinessReceiver,
            IntentFilter().apply {
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(android.app.UiModeManager.ACTION_ENTER_CAR_MODE)
                addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
                addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
            },
            Context.RECEIVER_EXPORTED,
        )
        app.registerReceiver(
            aclReceiver,
            IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            },
            Context.RECEIVER_EXPORTED,
        )

        fieldLog.onStatusChanged = {
            if (Looper.myLooper() == Looper.getMainLooper()) update { it.copy(fieldLog = fieldLog.status()) }
            else handler.post { update { it.copy(fieldLog = fieldLog.status()) } }
        }
        fieldLog.start()
        update { it.copy(fieldLog = fieldLog.status()) }

        refresh()
        event("PROCESS_START_OFF")

        var lastUserEnabledWallMs = 0L
        try {
            update { it.copy(serviceEnabled = activationPreference.enabled()) }
            lastUserEnabledWallMs = activationPreference.lastUserEnabledWallMs()
        } catch (_: Exception) {
            restoreSuppressedReason = "SETTINGS_READ_FAILED"
            update { it.copy(serviceStopReason = "SETTINGS_READ_FAILED") }
            event("SETTINGS_READ_FAILED")
        }

        try {
            val exit = app.getSystemService(ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(app.packageName, 0, 1)?.firstOrNull()
            if (restoreSuppressedReason == null &&
                serviceActivationRequiresExplicitStart(exit?.reason, exit?.timestamp, lastUserEnabledWallMs)
            ) {
                restoreSuppressedReason = "USER_STOP"
            }
            update { it.copy(previousExitReason = exit?.reason, previousExitWallMs = exit?.timestamp) }
            if (exit != null) event("PROCESS_EXIT_OBSERVED")
        } catch (_: Exception) {
            // 프로세스 종료 이력 조회 실패는 서비스 준비를 막지 않는다.
        }
    }

    private fun postRestoreWhenLoaded() {
        // 두 복원 작업 중 마지막 콜백이 진입한다. 큐 대기 중 들어온 OFF도 실행 시 재확인한다.
        if (guardRestoreAction(state.value, restoreSuppressedReason, guardStartPending) != GuardRestoreAction.WAIT) {
            handler.post { restoreServiceIfEnabled() }
        }
    }

    // ── VIN ────────────────────────────────────────────────────────────────────

    fun saveVehicleVin(input: String) = vehicleVinController.save(input)
    fun vehicleVinChangeBlockedReason(): String? = vehicleVinController.changeBlockedReason()
    internal fun vehicleVinSnapshot(): String? = vehicleVinController.snapshot()

    private fun vehicleVinWorkBlockedReason(): String? {
        val s = state.value
        if (diagnosticCleanupUncertain) return "VIN_CHANGE_BLOCKED_CLEANUP"
        if (productVoiceLease != null || fleetCommandRunning || policy.current != null || microphone != null ||
            speechDiagnosticId != null || s.sessionId != null || s.speechDiagnosticActive ||
            s.serviceEnabled || s.serviceActive || s.diagnosticQueryRunning
        ) return "VIN_CHANGE_BLOCKED_ACTIVE_WORK"
        if (!activityVisible) return "VISIBLE_UI_REQUIRED"
        if (app.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false) return "UNLOCKED_UI_REQUIRED"
        return null
    }

    private fun vehicleVinSaving(): Boolean = vehicleVinController.state.status == VehicleVinStatus.SAVING

    // ── Fleet 설정 · 가상 키 · OAuth ───────────────────────────────────────────

    private fun restoreFleetState() {
        scope.launch {
            val (configStatus, config, authStatus, keyReady, fingerprint, grantedScopes) = withContext(Dispatchers.IO) {
                val (cfgStatus, cfg) = fleetConfigStore?.status() ?: (FleetConfigStatus.UNCONFIGURED to null)
                val (tokStatus, tokens) = fleetTokenStore?.status() ?: (FleetAuthStatus.SIGNED_OUT to null)
                val ready = if (productionStores) fleetVirtualKeyStore.isReady() else false
                val fp = if (ready) try { fleetVirtualKeyStore.publicKeyFingerprint() } catch (_: Exception) { null } else null
                FleetRestoreResult(cfgStatus, cfg, tokStatus, ready, fp, tokens?.accessToken?.let(::extractGrantedScopes).orEmpty())
            }
            val bleKey = if (productionStores) withContext(Dispatchers.IO) {
                try { TeslaBleKeyStore().hasKey() } catch (_: Exception) { null }
            } else null
            cachedFleetConfig = config
            update { current ->
                current.copy(
                    fleet = current.fleet.copy(
                        configStatus = configStatus,
                        authStatus = authStatus,
                        bleKeyPresent = bleKey,
                        grantedScopes = grantedScopes,
                        usage = fleetUsage.snapshot(),
                        virtualKeyReady = keyReady,
                        publicKeyFingerprint = fingerprint,
                        usingImportedKey = fleetVirtualKeyStore.usingImportedKey,
                        signingKeyFailed = productionStores && !keyReady,
                        domain = config?.domain,
                        region = config?.region ?: current.fleet.region,
                    ),
                )
            }
            if (productionStores) event(when (bleKey) {
                true -> "BLE_KEY_PRESENT"
                false -> "BLE_KEY_ABSENT"
                null -> "BLE_KEY_UNKNOWN"
            })
            postRestoreWhenLoaded()
        }
    }

    private data class FleetRestoreResult(
        val configStatus: FleetConfigStatus,
        val config: FleetConfig?,
        val authStatus: FleetAuthStatus,
        val virtualKeyReady: Boolean,
        val fingerprint: String?,
        val grantedScopes: List<String>,
    )

    internal fun canEditFleetConfig(): Boolean = fleetConfigStore != null && activityVisible &&
        productVoiceLease == null && !fleetCommandRunning && !state.value.fleet.signingKeyPending &&
        state.value.fleet.configStatus != FleetConfigStatus.CHECKING &&
        state.value.fleet.configStatus != FleetConfigStatus.SAVING &&
        app.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false

    internal fun changeFleetSigningKey(pem: ByteArray?) {
        check(Looper.myLooper() == Looper.getMainLooper())
        val controller = fleetController
        if (controller == null || !canEditFleetConfig() || state.value.diagnosticQueryRunning) {
            pem?.fill(0)
            update { it.copy(fleet = it.fleet.copy(signingKeyFailed = true)) }
            return
        }
        update { it.copy(fleet = it.fleet.copy(signingKeyPending = true, signingKeyFailed = false)) }
        scope.launch {
            val fingerprint = try {
                withContext(Dispatchers.IO) {
                    controller.changeSigningKey(pem)
                    fleetVirtualKeyStore.publicKeyFingerprint()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            } finally {
                pem?.fill(0)
            }
            update {
                val fleet = it.fleet
                it.copy(fleet = fleet.copy(
                    signingKeyPending = false,
                    signingKeyFailed = fingerprint == null,
                    virtualKeyReady = fingerprint != null || fleet.virtualKeyReady,
                    usingImportedKey = fleetVirtualKeyStore.usingImportedKey,
                    publicKeyFingerprint = fingerprint ?: fleet.publicKeyFingerprint,
                    partnerRegistrationStatus = if (fingerprint != null) null else fleet.partnerRegistrationStatus,
                ))
            }
        }
    }

    internal fun saveFleetConfig(config: FleetConfig?): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        val store = fleetConfigStore ?: return false
        if (!canEditFleetConfig()) return false
        update {
            it.copy(
                fleet = it.fleet.copy(
                    configStatus = FleetConfigStatus.SAVING,
                    writeFailed = false,
                    partnerRegistrationStatus = null,
                ),
            )
        }
        scope.launch {
            val (saved, statusPair) = withContext(Dispatchers.IO) {
                val ok = store.save(config)
                if (config == null) {
                    fleetOAuthClient?.clearSession()
                    fleetSessionCacheStore?.save(null)
                }
                ok to store.status()
            }
            cachedFleetConfig = statusPair.second
            val expected = if (config == null) FleetConfigStatus.UNCONFIGURED else FleetConfigStatus.READY
            val authStatus = if (config == null) FleetAuthStatus.SIGNED_OUT else state.value.fleet.authStatus
            update { current ->
                current.copy(
                    fleet = current.fleet.copy(
                        configStatus = statusPair.first,
                        authStatus = authStatus,
                        grantedScopes = if (config == null) emptyList() else current.fleet.grantedScopes,
                        domain = statusPair.second?.domain,
                        region = statusPair.second?.region ?: current.fleet.region,
                        writeFailed = !saved || statusPair.first != expected,
                    ),
                )
            }
        }
        return true
    }

    internal fun fleetPublicKeyPem(): String? = if (productionStores && !state.value.fleet.signingKeyPending) {
        try {
            val pem = fleetVirtualKeyStore.publicKeyPem()
            val fp = fleetVirtualKeyStore.publicKeyFingerprint()
            update { it.copy(fleet = it.fleet.copy(virtualKeyReady = true, publicKeyFingerprint = fp)) }
            pem
        } catch (_: Exception) {
            null
        }
    } else null

    internal fun createFleetAuthUrl(): String? {
        val config = cachedFleetConfig ?: return null
        val oauth = fleetOAuthClient ?: return null
        return oauth.createAuthorizationUrl(config)
    }

    internal fun fleetVirtualKeyPairUrl(): String? {
        val domain = cachedFleetConfig?.domain ?: return null
        return "https://tesla.com/_ak/$domain"
    }

    internal fun handleFleetOAuthCallback(code: String?, stateParam: String?, error: String?) {
        val oauth = fleetOAuthClient ?: return
        scope.launch {
            val result = oauth.exchangeAuthorizationCode(code, stateParam, error)
            when (result) {
                is FleetTokenResult.Valid -> {
                    val scopes = result.grantedScopes
                    update {
                        it.copy(
                            fleet = it.fleet.copy(
                                authStatus = FleetAuthStatus.SIGNED_IN,
                                grantedScopes = scopes,
                            ),
                        )
                    }
                    record("FLEET_OAUTH_SIGNED_IN", grantedScopes = scopes)
                }
                is FleetTokenResult.ReloginRequired -> {
                    update {
                        it.copy(
                            fleet = it.fleet.copy(
                                authStatus = FleetAuthStatus.EXPIRED_NEEDS_LOGIN,
                                grantedScopes = emptyList(),
                                reason = safeFleetReason(result.reason),
                            ),
                        )
                    }
                    event("FLEET_OAUTH_FAILED")
                }
                is FleetTokenResult.TransientFailure -> {
                    update { it.copy(fleet = it.fleet.copy(reason = safeFleetReason(result.reason))) }
                    event("FLEET_OAUTH_FAILED")
                }
            }
        }
    }

    internal fun logoutFleet() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (productVoiceLease != null || fleetCommandRunning) return
        scope.launch {
            withContext(Dispatchers.IO) {
                fleetOAuthClient?.clearSession()
                fleetSessionCacheStore?.save(null)
            }
            update {
                it.copy(
                    fleet = it.fleet.copy(
                        authStatus = FleetAuthStatus.SIGNED_OUT,
                        grantedScopes = emptyList(),
                        stage = FleetStage.IDLE,
                        frunkCommandSent = false,
                        frunkCommandAcknowledged = false,
                    ),
                )
            }
            event("FLEET_SIGNED_OUT")
        }
    }

    internal fun registerFleetPartnerDomain() {
        check(Looper.myLooper() == Looper.getMainLooper())
        val config = cachedFleetConfig ?: return
        val oauth = fleetOAuthClient ?: return
        update { it.copy(fleet = it.fleet.copy(partnerRegistrationStatus = "등록 요청 중")) }
        scope.launch {
            val result = oauth.registerPartnerDomain(config)
            val label = when (result) {
                PartnerRegistrationResult.Registered -> "도메인 등록 완료"
                is PartnerRegistrationResult.Failed -> "등록 실패 (${result.reason})"
            }
            update { it.copy(fleet = it.fleet.copy(partnerRegistrationStatus = label)) }
        }
    }

    internal fun runDiagnosticVehicleQuery() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (state.value.diagnosticQueryRunning || state.value.fleet.signingKeyPending ||
            productVoiceLease != null || fleetCommandRunning) return
        val config = cachedFleetConfig
        val vin = vehicleVinSnapshot()
        val controller = fleetController
        if (config == null || vin == null || controller == null) {
            diagnosticQueryFailed("FLEET_QUERY_NOT_READY")
            return
        }
        update { it.copy(diagnosticQueryRunning = true, diagnosticQueryError = null, diagnosticSnapshot = null) }
        scope.launch {
            val result = try {
                controller.queryVehicleState(config, vin)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                diagnosticQueryFailed(FleetFrunkController.classifyReason(error))
                return@launch
            }
            result.fold(
                onSuccess = { snapshot ->
                    update {
                        it.copy(
                            diagnosticQueryRunning = false,
                            diagnosticSnapshot = snapshot,
                            diagnosticQueryError = null,
                        )
                    }
                    record("FLEET_DIAGNOSTIC_QUERY_OK", fleetOutcome = FleetDiagnosticOutcome(null, snapshot))
                },
                onFailure = { diagnosticQueryFailed(it.message) },
            )
        }
    }

    private fun diagnosticQueryFailed(code: String?) {
        val reason = safeFleetReason(code)
        update {
            it.copy(
                diagnosticQueryRunning = false,
                diagnosticSnapshot = null,
                diagnosticQueryError = reason,
                fleet = if (reason == "AUTH_RELOGIN_REQUIRED") it.fleet.copy(
                    authStatus = FleetAuthStatus.EXPIRED_NEEDS_LOGIN,
                    grantedScopes = emptyList(),
                ) else it.fleet,
            )
        }
        record("FLEET_DIAGNOSTIC_QUERY_FAILED", fleetOutcome = FleetDiagnosticOutcome(reason))
    }

    // ── 스캔 없는 근접 감지 + 서비스 ON/OFF ────────────────────────────────────

    fun setVehicleServiceEnabled(enabled: Boolean) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (!enabled) {
            stopFleetService("DISABLED")
            return
        }
        if (state.value.serviceActive || guardStartPending) return
        startFleetService(restoring = false)
    }

    fun vehicleServiceBlockedReason(requireVisible: Boolean = true): String? {
        if (diagnosticCleanupUncertain) return "LOCAL_CLEANUP_FAILED_RESTART_REQUIRED"
        vehicleVinController.readinessReason()?.let { return it }
        if (requireVisible && !activityVisible) return "VISIBLE_UI_REQUIRED"
        if (productVoiceLease != null || fleetCommandRunning) return "LEASE_UNAVAILABLE"
        val s = state.value
        if (policy.current != null || microphone != null || s.speechDiagnosticActive) return "LEASE_UNAVAILABLE"
        if (!s.notificationListenerGranted && !s.bluetoothPermission) return "PROXIMITY_ACCESS_REQUIRED"
        if (productionStores && !(s.bluetoothPermission && s.fleet.bleKeyPresent == true)) {
            if (s.fleet.configStatus != FleetConfigStatus.READY) return "FLEET_CONFIG_REQUIRED"
            if (s.fleet.authStatus != FleetAuthStatus.SIGNED_IN) return "FLEET_LOGIN_REQUIRED"
        }
        return null
    }

    private fun startFleetService(restoring: Boolean) {
        refresh()
        val blocked = vehicleServiceBlockedReason(requireVisible = !restoring)
        if (blocked != null) {
            if (guardService != null) stopFleetService(blocked)
            else update { it.copy(serviceStopReason = blocked) }
            return
        }
        if (!restoring) {
            val saved = try { activationPreference.setEnabled(true) } catch (_: Exception) { false }
            if (!saved) {
                restoreSuppressedReason = "SETTINGS_WRITE_FAILED"
                update { it.copy(serviceStopReason = "SETTINGS_WRITE_FAILED") }
                event("SETTINGS_WRITE_FAILED")
                return
            }
            restoreSuppressedReason = null
            explicitStartPending = true
            update { it.copy(serviceEnabled = true, serviceStopReason = null) }
        }
        // 서비스 요청 접수와 실제 foreground 승격을 구분한다. 격리 runtime은 실서비스를 건드리지 않는다.
        if (productionStores && guardService == null) {
            guardStartPending = true
            if (!ProximityGuardService.start(app)) guardStartDenied()
            return
        }
        val explicitStart = explicitStartPending
        if (explicitStart) productHaptics.serviceStarted()
        explicitStartPending = false
        trialId = UUID.randomUUID().toString()
        proximityCoordinator.arm()
        update {
            it.copy(
                serviceEnabled = true,
                serviceActive = true,
                serviceStopReason = null,
                proximity = proximityCoordinator.snapshot(notificationListenerConnected, lastGattCount),
                fleet = it.fleet.beginApproach(explicitStart),
                productVoice = ProductVoiceState(),
            )
        }
        event("FLEET_ON")
    }

    fun stopFleetService(reason: String = "USER_STOP") {
        check(Looper.myLooper() == Looper.getMainLooper())
        val userStop = reason == "USER_STOP" || reason == "DISABLED" ||
            reason == "PRODUCT_VOICE_NOTIFICATION_STOP" || reason == "PROXIMITY_NOTIFICATION_STOP"
        guardStartPending = false
        explicitStartPending = false
        guardService = null
        if (productionStores) app.stopService(Intent(app, ProximityGuardService::class.java))
        var stopReason = reason
        if (userStop) {
            productHaptics.userOff()
            restoreSuppressedReason = "USER_STOP"
            val saved = try { activationPreference.setEnabled(false) } catch (_: Exception) { false }
            if (!saved) {
                restoreSuppressedReason = "SETTINGS_WRITE_FAILED"
                stopReason = "SETTINGS_WRITE_FAILED"
            }
        }
        val action = proximityCoordinator.disarm(stopReason)
        if (action is ProximityAction.Leave) {
            stopProductVoice(action.reason)
        } else {
            stopProductVoice(stopReason)
        }
        trialId = null
        update {
            it.copy(
                serviceEnabled = if (userStop) false else it.serviceEnabled,
                serviceActive = false,
                serviceStopReason = stopReason,
                stopReason = stopReason,
                proximity = proximityCoordinator.snapshot(notificationListenerConnected, lastGattCount),
            )
        }
        event("FLEET_OFF")
    }

    internal fun guardEnabled(): Boolean {
        if (!state.value.serviceEnabled || restoreSuppressedReason != null) return false
        if (try { activationPreference.enabled() } catch (_: Exception) { false }) return true
        restoreSuppressedReason = "SETTINGS_READ_FAILED"
        stopFleetService("SETTINGS_READ_FAILED")
        return false
    }

    internal fun guardStarted(service: ProximityGuardService) {
        guardService = service
        guardStartPending = false
        restoreServiceIfEnabled()
    }

    internal fun guardDestroyed(service: ProximityGuardService) {
        if (guardService === service) stopFleetService("PROXIMITY_FGS_DESTROYED")
    }

    internal fun guardStartDenied() {
        stopFleetService("PROXIMITY_FGS_START_DENIED")
        event("PROXIMITY_FGS_START_DENIED")
    }

    internal fun restoreServiceIfEnabled() {
        check(Looper.myLooper() == Looper.getMainLooper())
        val s = state.value
        when (guardRestoreAction(s, restoreSuppressedReason, guardStartPending)) {
            GuardRestoreAction.SUPPRESSED -> update { it.copy(serviceStopReason = restoreSuppressedReason) }
            GuardRestoreAction.WAIT -> return
            GuardRestoreAction.START -> startFleetService(restoring = true)
        }
    }

    internal fun onSystemRecovered() {
        handler.post {
            refresh()
            restoreServiceIfEnabled()
        }
    }

    // 차량 모드는 중지 신호로만 쓴다. 일반 이어폰 연결이나 통화는 탑승 근거가 아니다.
    private fun endProximity() {
        val action = proximityCoordinator.endObservation(now())
        update { it.copy(proximity = proximityCoordinator.snapshot(notificationListenerConnected, lastGattCount)) }
        handleProximityAction(action)
    }

    internal fun onNotificationListenerChanged(connected: Boolean, initialPhoneKeyConnected: Boolean) {
        handler.post {
            notificationListenerConnected = connected
            if (!connected && state.value.proximity.phoneKeyConnected) endProximity()
            proximityCoordinator.syncInitialPhoneKeyState(initialPhoneKeyConnected)
            update {
                it.copy(
                    notificationListenerGranted = TeslaNotificationListener.isNotificationAccessGranted(app),
                    proximity = proximityCoordinator.snapshot(notificationListenerConnected, lastGattCount),
                )
            }
        }
    }

    internal fun onProximitySignal(signal: ProximitySignal, gattSnapshot: GattSnapshot? = null) {
        val receivedTrial = trialId
        handler.post {
            if (trialId != receivedTrial) return@post
            if (gattSnapshot != null) lastGattCount = gattSnapshot.connectedCount
            val eventCode = when (signal.source) {
                ProximitySignalSource.TESLA_NOTIFICATION ->
                    if (signal.kind == ProximitySignalKind.CONNECTED) "PHONE_KEY_CONNECTED" else "PHONE_KEY_DISCONNECTED"
                ProximitySignalSource.BT_ACL_LE ->
                    if (signal.kind == ProximitySignalKind.CONNECTED) "LE_CONNECTED" else "LE_DISCONNECTED"
                ProximitySignalSource.GATT_SNAPSHOT -> null
            }
            eventCode?.let(::event)
            val action = proximityCoordinator.onSignal(signal, notificationListenerConnected)
            update {
                it.copy(proximity = proximityCoordinator.snapshot(notificationListenerConnected, lastGattCount))
            }
            handleProximityAction(action)
        }
    }

    private fun handleProximityAction(action: ProximityAction) {
        when (action) {
            ProximityAction.None -> Unit
            is ProximityAction.ScheduleDebounce -> {
                handler.postDelayed({
                    val resolved = proximityCoordinator.onDebounceElapsed(action.token, now())
                    update {
                        it.copy(proximity = proximityCoordinator.snapshot(notificationListenerConnected, lastGattCount))
                    }
                    handleProximityAction(resolved)
                }, action.delayMs)
            }
            is ProximityAction.Enter -> {
                event("PROXIMITY_ENTER")
                onProximityEntered()
            }
            is ProximityAction.Leave -> {
                approachGeneration++
                event("PROXIMITY_LEAVE")
                stopProductVoice(action.reason)
            }
        }
    }

    private fun onProximityEntered() {
        approachGeneration++
        val s = state.value
        if (!s.serviceEnabled || !s.serviceActive || s.fleet.signingKeyPending) return
        if (app.getSystemService(android.app.UiModeManager::class.java)?.currentModeType ==
            android.content.res.Configuration.UI_MODE_TYPE_CAR) {
            endProximity()
            return
        }
        val vin = vehicleVinSnapshot() ?: return

        val blocked = productVoicePreparationReason()
        if (blocked != null) {
            update { it.copy(productVoice = ProductVoiceState(ProductVoiceStage.BLOCKED, blocked)) }
            return
        }
        if (productVoiceLease != null || fleetCommandRunning || policy.current != null ||
            microphone != null || s.speechDiagnosticActive
        ) {
            return
        }
        val phrases = s.wakeWord.phrases ?: run {
            update {
                it.copy(productVoice = ProductVoiceState(ProductVoiceStage.BLOCKED, "PRODUCT_WAKE_WORD_UNAVAILABLE"))
            }
            return
        }

        val keyStatus = s.openAiKeyStatus
        val preload = ProductVoicePreload(phrases)
        preload.start(scope) { canceled ->
            val deferLocal = ProductVoicePreload.deferLocal(keyStatus) { ProductTranscription.online(app) }
            ProductVoiceModels.prepare(app, ::now, phrases, deferLocal, canceled)
        }

        val lease = ProductVoiceLease(
            id = ++nextProductVoiceId,
            vin = vin,
            phrases = phrases,
            preload = preload,
            keyStatus = keyStatus,
        )
        productVoiceLease = lease
        update {
            it.copy(
                productVoice = ProductVoiceState(ProductVoiceStage.PREPARING),
                productVoiceRecognitionOutcome = null,
                fleet = it.fleet.beginApproach(),
            )
        }
        event("PRODUCT_VOICE_START_REQUESTED")
        if (assistant?.startProductVoice(lease.id) != true) {
            lease.sealed = true
            productVoiceLease = null
            closeUnclaimedPreload(lease.preload)
            update { it.copy(productVoice = ProductVoiceState(ProductVoiceStage.BLOCKED, "VOICE_FGS_START_FAILED")) }
            return
        }
        handler.postDelayed({
            if (productVoiceLease === lease && lease.service == null) {
                lease.sealed = true
                ProductMicrophoneService.abandonPending(lease.id)
                productVoiceLease = null
                closeUnclaimedPreload(lease.preload)
                update {
                    it.copy(productVoice = ProductVoiceState(ProductVoiceStage.BLOCKED, "VOICE_FGS_START_TIMEOUT"))
                }
            }
        }, 5_000L)
    }

    private fun closeUnclaimedPreload(preload: ProductVoicePreload) {
        scope.launch {
            val clean = preload.closeUnclaimed()
            if (!clean) {
                diagnosticCleanupUncertain = true
                update {
                    it.copy(
                        productVoice = ProductVoiceState(
                            ProductVoiceStage.FAILED,
                            ProductVoiceSession.CLEANUP_FAILED,
                        ),
                    )
                }
                event("PRODUCT_VOICE_CLEANUP_FAILED")
            }
        }
    }

    // ── 제품 음성 파이프라인 (기존 100% 재사용) ───────────────────────────────

    private fun productVoicePreparationReason(): String? = when {
        diagnosticCleanupUncertain -> "LOCAL_CLEANUP_FAILED_RESTART_REQUIRED"
        !state.value.productVoiceConsent -> "PRODUCT_VOICE_CONSENT_REQUIRED"
        state.value.wakeWord.phrases == null -> "PRODUCT_WAKE_WORD_UNAVAILABLE"
        !granted(Manifest.permission.RECORD_AUDIO) -> "MIC_PERMISSION_REQUIRED"
        assistant?.productVoiceAvailable() != true ->
            if (assistantActive()) "ASSISTANT_NOT_READY" else "DEFAULT_ASSISTANT_REQUIRED"
        else -> null
    }

    internal fun productAssistantReady(service: AssistantService) {
        if (assistant !== service || !assistantActive()) return
        refresh()
    }

    internal fun productAssistantUnavailable(service: AssistantService) {
        if (assistant != null && assistant !== service) return
        stopProductVoice("ASSISTANT_UNAVAILABLE")
    }

    internal fun productVoiceAllowed(id: Long): String? {
        val lease = productVoiceLease ?: return "LEASE_LOST"
        if (lease.id != id || lease.sealed) return "LEASE_LOST"
        if (!state.value.serviceEnabled || !state.value.serviceActive) return "DISABLED"
        if (vehicleVinSnapshot() != lease.vin) return "ASSOCIATION_CHANGED"
        return productVoicePreparationReason()
    }

    internal fun productVoiceServiceStarted(id: Long, service: ProductMicrophoneService): SpeechCommandPhraseSet? {
        check(Looper.myLooper() == Looper.getMainLooper())
        val lease = productVoiceLease ?: return null
        if (lease.id != id || lease.service != null) return null
        lease.service = service
        return if (productVoiceAllowed(id) == null) lease.phrases else null
    }

    internal fun productVoiceKeySource(id: Long, service: ProductMicrophoneService): ProductVoiceKeySource {
        val lease = productVoiceLease
        check(lease != null && lease.id == id && lease.service === service && !lease.sealed)
        return ProductVoiceKeySource(lease.keyStatus, lease.keyStatus.reader(voiceKeys))
    }

    internal suspend fun takeProductModels(
        id: Long,
        service: ProductMicrophoneService,
    ): ProductVoiceModels.Preparation? {
        val lease = productVoiceLease ?: return null
        if (lease.id != id || lease.service !== service) return null
        return lease.preload.take(productVoiceAllowed(id) == null)
    }

    internal fun productVoiceChanged(id: Long, value: ProductVoiceState) {
        val lease = productVoiceLease ?: return
        if (lease.id != id || (lease.sealed && value.stage != ProductVoiceStage.STOPPING)) return
        if (state.value.productVoice == value) return
        update {
            it.copy(
                productVoice = value,
                productVoiceRecognitionOutcome =
                    if (value.stage == ProductVoiceStage.RECOGNIZING ||
                        value.stage == ProductVoiceStage.COMMAND_READY
                    ) null else it.productVoiceRecognitionOutcome,
            )
        }
        event("PRODUCT_VOICE_STATE_CHANGED")
    }

    internal fun productVoiceDiagnosed(
        id: Long,
        service: ProductMicrophoneService,
        value: ProductVoiceDiagnostic,
        text: String? = null,
        reason: String? = null,
    ) {
        check(Looper.myLooper() == Looper.getMainLooper())
        val lease = productVoiceLease ?: return
        if (lease.id != id || lease.service !== service) return
        val utterance = if ((value.utteranceBytes ?: 0) > 0 && value.outcome != "PREPARED" &&
            value.outcome != "CLOSED"
        ) ++lease.utterance else null
        val normal = value.outcome == "EMPTY" || value.outcome == "GRAMMAR_NO_MATCH" || value.outcome == "ACCEPTED"
        val blocked = if (normal && utterance != null) {
            val readinessReason = when {
                lease.sealed -> state.value.productVoice.reason ?: "LEASE_LOST"
                else -> try {
                    val readiness = productTranscriptReadiness
                    if (readiness == null) productVoiceAllowed(id) else readiness(id)
                } catch (_: Exception) {
                    "PRODUCT_VOICE_READINESS_UNKNOWN"
                } catch (_: LinkageError) {
                    "PRODUCT_VOICE_READINESS_UNKNOWN"
                }
            }
            readinessReason ?: when {
                value.microphoneReleased != true || value.streamCleanupConfirmed != true ||
                    (value.outcome == "ACCEPTED" && value.recognizerCleanupConfirmed != true) ->
                    "PRODUCT_VOICE_CLEANUP_FAILED_RESTART_REQUIRED"
                text == null -> "PRODUCT_VOICE_DECODE_FAILED"
                else -> null
            }
        } else null
        val observation = if (blocked != null) value.copy(outcome = "SEALED") else value
        val observationReason = blocked ?: reason
        val field = record(ProductVoiceDiagnosticJson.EVENT, productVoiceDiagnostic = observation) ?: return
        if (utterance == null) return
        val retainText = normal && blocked == null
        if (!retainText && ((observation.outcome != "FAILURE" && observation.outcome != "SEALED" &&
                observation.outcome != "TRUNCATED") || observationReason == null)
        ) return
        val fixedReason = when (observation.outcome) {
            "EMPTY" -> "FRUNK_VOICE_EMPTY"
            "GRAMMAR_NO_MATCH" -> "FRUNK_VOICE_GRAMMAR_NO_MATCH"
            "ACCEPTED" -> null
            else -> observationReason
        }
        val transcript = ProductVoiceTranscriptRecord(
            processId = field.processId,
            trialId = field.trialId,
            voiceLeaseId = id,
            utterance = utterance,
            wallTimeMs = field.wallTimeMs,
            elapsedRealtimeMs = field.elapsedRealtimeMs,
            appVersion = field.appVersion,
            text = if (retainText) text else null,
            diagnostic = observation,
            reason = fixedReason,
        )
        update {
            it.copy(
                productVoiceResults = (listOf(transcript) + it.productVoiceResults).take(5),
                productVoiceRecognitionOutcome = when (observation.outcome) {
                    "EMPTY", "GRAMMAR_NO_MATCH", "TRUNCATED" -> observation.outcome
                    else -> null
                },
            )
        }
        try {
            productTranscriptWriter.submit(transcript)
        } catch (_: Exception) {
            productTranscriptWritten(ProductVoiceTranscriptWriteResult.WRITE_FAILED)
        } catch (_: LinkageError) {
            productTranscriptWritten(ProductVoiceTranscriptWriteResult.WRITE_FAILED)
        }
    }

    internal fun productVoiceFinished(
        id: Long,
        service: ProductMicrophoneService,
        completion: ProductVoiceCompletion,
    ) {
        check(Looper.myLooper() == Looper.getMainLooper())
        val lease = productVoiceLease ?: return
        if (lease.id != id || lease.service !== service) return
        val clean = completion.microphoneReleased && completion.cleanupConfirmed
        val allowed = if (lease.sealed) state.value.productVoice.reason ?: "LEASE_LOST" else productVoiceAllowed(id)
        lease.sealed = true
        if (!clean) {
            completion.gate?.cancel("FRUNK_VOICE_CLEANUP_FAILED")
            diagnosticCleanupUncertain = true
            update {
                it.copy(
                    productVoice = ProductVoiceState(
                        ProductVoiceStage.FAILED,
                        "PRODUCT_VOICE_CLEANUP_FAILED_RESTART_REQUIRED",
                    ),
                )
            }
            event("PRODUCT_VOICE_CLEANUP_FAILED")
            return
        }
        productVoiceLease = null
        closeUnclaimedPreload(lease.preload)

        val gate = completion.gate
        val dispatch = allowed == null && gate != null &&
            gate.takeForDispatch(now(), inputReleased = true, cleanupConfirmed = true)
        if (dispatch) {
            update { it.copy(productVoice = ProductVoiceState(ProductVoiceStage.COMMAND_READY)) }
            event("PRODUCT_VOICE_COMMAND_ACCEPTED")
            dispatchFrunkOpen(lease.vin)
            return
        }
        gate?.cancel(allowed ?: completion.reason ?: "FRUNK_VOICE_HANDOFF_BLOCKED")
        val reason = allowed ?: completion.reason ?: gate?.reason ?: "FRUNK_VOICE_HANDOFF_BLOCKED"
        proximityCoordinator.markSessionEnded(now(), reason)
        update {
            it.copy(
                productVoice = ProductVoiceState(ProductVoiceStage.STOPPED, reason),
                proximity = proximityCoordinator.snapshot(notificationListenerConnected, lastGattCount),
            )
        }
        event("PRODUCT_VOICE_STOPPED")
    }

    private fun dispatchFrunkOpen(vin: String) {
        if (fleetCommandRunning) return
        fleetCommandRunning = true
        val controller = fleetController
        val config = cachedFleetConfig
        val commandTrial = trialId
        val generation = approachGeneration
        val started = now()
        fun current(): Boolean {
            val s = state.value
            return trialId == commandTrial && generation == approachGeneration && s.serviceActive && s.serviceEnabled &&
                s.productVoiceConsent && s.proximity.stage == com.heytesla.app.proximity.ProximityStage.NEAR &&
                cachedFleetConfig === config && now() - started in 0 until 40_000L
        }
        scope.launch {
            try {
                onFleetStageChanged(FleetStage.CHECKING_VEHICLE, null)
                val read: (suspend () -> FleetVehicleSnapshot?)? =
                    if (controller != null && config != null && state.value.fleet.authStatus == FleetAuthStatus.SIGNED_IN) {
                        { controller.queryVehicleState(config, vin).getOrNull() }
                    } else null
                var route = FrunkRoute.BLE_ONESHOT
                val attempt = BleAttempt(::now, ::current)
                val result = attempt.execute({
                    oneShotFrunk(app, vin, ::now, it, read)
                }) { reason ->
                    if (controller == null || config == null) return@execute FleetCommandResult.Blocked(reason)
                    route = FrunkRoute.FLEET_FALLBACK
                    record("BLE_FALLBACK_TO_FLEET", fleetOutcome = FleetDiagnosticOutcome(reason,
                        route = route, elapsedMs = now() - started, discovery = attempt.discovery))
                    if (!current() || vehicleVinSnapshot() != vin) FleetCommandResult.Blocked("COMMAND_CANCELED")
                    else controller.executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin, ::current)
                }
                val outcome = FleetDiagnosticOutcome(result.diagnostic.reason, result.diagnostic.snapshot,
                    route, now() - started, attempt.discovery)
                update { it.copy(fleet = it.fleet.copy(lastRoute = route)) }
                if (trialId != commandTrial || approachGeneration != generation) {
                    val code = when (result) {
                        is FleetCommandResult.Acknowledged -> "TESLA_FRUNK_COMMAND_ACKNOWLEDGED"
                        is FleetCommandResult.Blocked -> "TESLA_FRUNK_BLOCKED"
                        is FleetCommandResult.TimeoutUnknown -> "TESLA_FRUNK_RESULT_UNKNOWN"
                        is FleetCommandResult.Failed -> "TESLA_FRUNK_FAILED"
                    }
                    record(code, fleetOutcome = outcome)
                    return@launch
                }
                when (result) {
                    is FleetCommandResult.Acknowledged -> {
                        proximityCoordinator.markCommandCompleted(now())
                        update {
                            it.copy(
                                fleet = it.fleet.copy(
                                    stage = FleetStage.ACKNOWLEDGED,
                                    lastShiftState = result.diagnostic.snapshot?.shiftState,
                                    frunkCommandSent = true,
                                    frunkCommandAcknowledged = true,
                                    lastLatencyMs = result.totalMs,
                                    reason = null,
                                ),
                                proximity = proximityCoordinator.snapshot(notificationListenerConnected, lastGattCount),
                            )
                        }
                        productHaptics.acknowledged()
                        record("TESLA_FRUNK_COMMAND_ACKNOWLEDGED", fleetOutcome = outcome)
                    }
                    is FleetCommandResult.TimeoutUnknown -> {
                        proximityCoordinator.markCommandCompleted(now())
                        update {
                            it.copy(
                                fleet = it.fleet.copy(
                                    stage = FleetStage.TIMEOUT_UNKNOWN,
                                    frunkCommandSent = true,
                                    frunkCommandAcknowledged = false,
                                    lastLatencyMs = result.totalMs,
                                    reason = result.diagnostic.reason,
                                ),
                                proximity = proximityCoordinator.snapshot(notificationListenerConnected, lastGattCount),
                            )
                        }
                        productHaptics.finished(failed = true)
                        record("TESLA_FRUNK_RESULT_UNKNOWN", fleetOutcome = outcome)
                    }
                    is FleetCommandResult.Blocked -> {
                        proximityCoordinator.markSessionEnded(now(), checkNotNull(result.diagnostic.reason))
                        update {
                            it.copy(
                                fleet = it.fleet.copy(
                                    stage = FleetStage.BLOCKED,
                                    reason = result.diagnostic.reason,
                                ),
                                proximity = proximityCoordinator.snapshot(notificationListenerConnected, lastGattCount),
                            )
                        }
                        productHaptics.finished(failed = true)
                        record("TESLA_FRUNK_BLOCKED", fleetOutcome = outcome)
                    }
                    is FleetCommandResult.Failed -> {
                        proximityCoordinator.markSessionEnded(now(), checkNotNull(result.diagnostic.reason))
                        update {
                            it.copy(
                                fleet = it.fleet.copy(
                                    stage = FleetStage.FAILED,
                                    authStatus = if (result.authInvalid) FleetAuthStatus.EXPIRED_NEEDS_LOGIN
                                    else it.fleet.authStatus,
                                    grantedScopes = if (result.authInvalid) emptyList() else it.fleet.grantedScopes,
                                    reason = result.diagnostic.reason,
                                ),
                                proximity = proximityCoordinator.snapshot(notificationListenerConnected, lastGattCount),
                            )
                        }
                        productHaptics.finished(failed = true)
                        record("TESLA_FRUNK_FAILED", fleetOutcome = outcome)
                    }
                }
            } finally {
                fleetCommandRunning = false
            }
        }
    }

    private fun onFleetStageChanged(stage: FleetStage, reason: String?) {
        scope.launch {
            update {
                it.copy(
                    fleet = it.fleet.copy(
                        stage = stage,
                        frunkCommandSent = it.fleet.frunkCommandSent || stage == FleetStage.SENDING_COMMAND,
                        reason = reason?.let(::safeFleetReason) ?: it.fleet.reason,
                    ),
                )
            }
        }
    }

    private fun recordFleetMetric(metric: FleetMetric) {
        handler.post {
            record("FLEET_METRIC", fleetMetric = metric)
        }
    }

    private fun stopProductVoice(reason: String) {
        val lease = productVoiceLease ?: return
        if (lease.sealed) return
        lease.sealed = true
        lease.preload.seal()
        update { it.copy(productVoice = ProductVoiceState(ProductVoiceStage.STOPPING, reason)) }
        val service = lease.service
        if (service != null) {
            service.stopProduct(reason)
        } else {
            ProductMicrophoneService.abandonPending(lease.id)
            productVoiceLease = null
            closeUnclaimedPreload(lease.preload)
            update { it.copy(productVoice = ProductVoiceState(ProductVoiceStage.STOPPED, reason)) }
        }
    }

    // ── OpenAI 키 · 호출어 · 진동 · 동의 ───────────────────────────────────────

    internal fun canEditOpenAiKey(): Boolean = voiceKeys != null && activityVisible &&
        productVoiceLease == null && state.value.openAiKeyStatus != OpenAiKeyStatus.CHECKING &&
        state.value.openAiKeyStatus != OpenAiKeyStatus.SAVING &&
        app.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false

    internal fun updateOpenAiKey(key: OpenAiKey?): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        val store = voiceKeys ?: return false
        if (!canEditOpenAiKey()) return false
        update { it.copy(openAiKeyStatus = OpenAiKeyStatus.SAVING, openAiKeyWriteFailed = false) }
        scope.launch {
            val (saved, status) = withContext(Dispatchers.IO) { store.update(key) to store.status() }
            val expected = if (key == null) OpenAiKeyStatus.ABSENT else OpenAiKeyStatus.REGISTERED
            update { it.copy(openAiKeyStatus = status, openAiKeyWriteFailed = !saved || status != expected) }
        }
        return true
    }

    internal fun canEditWakeWord(): Boolean = activityVisible && !state.value.wakeWord.pending &&
        app.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false

    internal fun wakeWordError(raw: String) = wakeWordPreference.inputError(raw)

    internal fun saveWakeWord(raw: String): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (!canEditWakeWord() || wakeWordError(raw) != null) return false
        val previous = state.value.wakeWord
        update { it.copy(wakeWord = previous.saving()) }
        scope.launch {
            val result = withContext(Dispatchers.IO) { wakeWordPreference.save(previous, raw) }
            update { it.copy(wakeWord = result) }
        }
        return true
    }

    fun setProductHaptics(value: Boolean) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (state.value.productHapticsPending || !activityVisible ||
            app.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false
        ) return
        if (!value) productHaptics.cancel()
        loadOrSaveHaptics(value)
    }

    private fun loadOrSaveHaptics(value: Boolean? = null) {
        update { it.copy(productHapticsPending = true, productHapticsPreferenceFailed = false) }
        scope.launch {
            try {
                val enabled = if (value == null) hapticPreference.read() else {
                    hapticPreference.write(value)
                    value
                }
                update { it.copy(productHapticsEnabled = enabled, productHapticsPending = false) }
            } catch (_: java.io.IOException) {
                update {
                    it.copy(
                        productHapticsEnabled = value != null && it.productHapticsEnabled,
                        productHapticsPending = false,
                        productHapticsPreferenceFailed = true,
                    )
                }
            }
        }
    }

    fun setProductVoiceConsent(value: Boolean) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (!activityVisible || app.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false) return
        if (!value) {
            update { it.copy(productVoiceConsent = false) }
            stopProductVoice("PRODUCT_VOICE_CONSENT_REQUIRED")
        }
        val saved = try { fieldMarker.edit().putBoolean("product_voice_consent", value).commit() }
            catch (_: Exception) { false }
        if (!saved) {
            update {
                it.copy(
                    productVoiceConsentSaveFailed = true,
                    productVoice = it.productVoice.copy(reason = "VOICE_PREFERENCE_FAILED"),
                )
            }
            return
        }
        update { it.copy(productVoiceConsent = value, productVoiceConsentSaveFailed = false) }
        event(if (value) "PRODUCT_VOICE_CONSENT_GRANTED" else "PRODUCT_VOICE_CONSENT_REVOKED")
    }

    // ── 음성 결과 보관 ─────────────────────────────────────────────────────────

    private fun productTranscriptWritten(result: ProductVoiceTranscriptWriteResult) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { productTranscriptWritten(result) }
            return
        }
        when (result) {
            ProductVoiceTranscriptWriteResult.SAVED ->
                update { it.copy(productTranscriptSavedCount = it.productTranscriptSavedCount + 1) }
            else -> update { it.copy(productTranscriptWriteFailure = result.name) }
        }
    }

    private fun restoreProductVoiceResults() {
        update { it.copy(productVoiceResultsLoading = true) }
        try {
            productTranscriptIo.execute {
                val result = try { productTranscriptStore.readRecent() }
                    catch (_: Exception) { ProductVoiceTranscriptReadResult(emptyList(), "READ_FAILED") }
                    catch (_: LinkageError) { ProductVoiceTranscriptReadResult(emptyList(), "READ_FAILED") }
                handler.post {
                    update { current ->
                        val recent = current.productVoiceResults
                        val restored = result.records.filter { old ->
                            recent.none { live ->
                                live.processId == old.processId &&
                                    live.voiceLeaseId == old.voiceLeaseId &&
                                    live.utterance == old.utterance
                            }
                        }
                        current.copy(
                            productVoiceResults = (recent + restored).take(5),
                            productVoiceResultsLoading = false,
                            productVoiceResultsReadFailure = result.failure,
                        )
                    }
                }
            }
        } catch (_: Exception) {
            update { it.copy(productVoiceResultsLoading = false, productVoiceResultsReadFailure = "READ_FAILED") }
        } catch (_: LinkageError) {
            update { it.copy(productVoiceResultsLoading = false, productVoiceResultsReadFailure = "READ_FAILED") }
        }
    }

    // ── 진단 세션 · 상태 새로고침 · 로그 ───────────────────────────────────────

    fun now() = SystemClock.elapsedRealtime()
    fun granted(permission: String) = app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    fun assistantActive() = VoiceInteractionService.isActiveService(app, ComponentName(app, AssistantService::class.java))
    fun update(block: (DiagnosticState) -> DiagnosticState) { mutable.value = block(mutable.value) }
    fun event(code: String) = event(code, null)

    internal fun event(code: String, speechTrial: SpeechTrialSummary?) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { eventOnMain(code, speechTrial) }
            return
        }
        eventOnMain(code, speechTrial)
    }

    private fun eventOnMain(code: String, speechTrial: SpeechTrialSummary?) {
        if (code == "FRUNK_VOICE_CLEANUP_FAILED" || code == "SPEECH_SUPPORT_DESTROY_FAILED") {
            diagnosticCleanupUncertain = true
        }
        record(code, speechTrial = speechTrial)
    }

    internal fun recordFrunkVoiceRecognition(result: FrunkVoiceRecognitionResult) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { record(FrunkVoiceRecognition.EVENT, frunkVoiceRecognition = result) }
            return
        }
        record(FrunkVoiceRecognition.EVENT, frunkVoiceRecognition = result)
    }

    private fun record(
        code: String,
        speechTrial: SpeechTrialSummary? = null,
        frunkVoiceRecognition: FrunkVoiceRecognitionResult? = null,
        productVoiceDiagnostic: ProductVoiceDiagnostic? = null,
        fleetMetric: FleetMetric? = null,
        fleetOutcome: FleetDiagnosticOutcome? = null,
        grantedScopes: List<String>? = null,
    ): FieldRecord? {
        recordEvent("${now()} ms · $code")
        return try {
            val field = FieldRecord(
                processId = processId,
                trialId = trialId,
                wallTimeMs = System.currentTimeMillis(),
                elapsedRealtimeMs = now(),
                appVersion = appVersion,
                event = code,
                state = fieldSnapshot(),
                speechTrial = speechTrial,
                frunkVoiceRecognition = frunkVoiceRecognition,
                productVoiceDiagnostic = productVoiceDiagnostic,
                fleet = fleetMetric,
                fleetOutcome = fleetOutcome,
                grantedScopes = grantedScopes,
            )
            fieldLog.enqueue(field)
            field
        } catch (_: Exception) {
            fieldLog.recordDroppedLocally()
            null
        }
    }

    private fun fieldSnapshot(): Map<String, Any?> {
        val s = state.value
        return linkedMapOf(
            FieldStateKeys.ENABLED to s.serviceEnabled,
            FieldStateKeys.OBSERVING to s.serviceActive,
            FieldStateKeys.PRESENT to (s.proximity.stage == com.heytesla.app.proximity.ProximityStage.NEAR),
            FieldStateKeys.BLUETOOTH to s.bluetooth,
            FieldStateKeys.ASSISTANT to s.assistant,
            FieldStateKeys.MIC_PERMISSION to s.microphonePermission,
            FieldStateKeys.BLUETOOTH_PERMISSION to s.bluetoothPermission,
            FieldStateKeys.NOTIFICATION_PERMISSION to s.notificationPermission,
            FieldStateKeys.SESSION_ACTIVE to (s.sessionId != null || productVoiceLease != null),
            FieldStateKeys.STOP_REASON to s.stopReason,
            FieldStateKeys.FRUNK_COMMAND_SENT to s.fleet.frunkCommandSent,
            FieldStateKeys.FRUNK_COMMAND_ACKNOWLEDGED to s.fleet.frunkCommandAcknowledged,
            FieldStateKeys.PRODUCT_VOICE_STAGE to s.productVoice.stage.name,
            FieldStateKeys.PRODUCT_VOICE_REASON to s.productVoice.reason,
            FieldStateKeys.PRODUCT_VOICE_CONSENT to s.productVoiceConsent,
        )
    }

    private fun recordEvent(line: String) {
        update { it.copy(events = (listOf(line) + it.events).take(32)) }
    }

    internal fun acquireSpeechDiagnostic(cancel: () -> Unit): SessionPolicy.Session? {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (vehicleVinSaving() || diagnosticCleanupUncertain || productVoiceLease != null || fleetCommandRunning) return null
        if (!activityVisible || policy.current != null || microphone != null ||
            state.value.serviceActive || state.value.speechDiagnosticActive ||
            !granted(Manifest.permission.RECORD_AUDIO)
        ) return null
        val session = policy.startDiagnostic(now()) ?: return null
        speechDiagnosticCancel = cancel
        speechDiagnosticId = session.id
        update { it.copy(speechDiagnosticActive = true) }
        return session
    }

    internal fun releaseSpeechDiagnostic(id: Long) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (speechDiagnosticId != id || policy.current?.let { it.id == id && it.diagnostic } != true) return
        policy.finish(id)
        speechDiagnosticCancel = null
        speechDiagnosticId = null
        update { it.copy(speechDiagnosticActive = false) }
    }

    fun refresh() {
        val bt = try {
            granted(Manifest.permission.BLUETOOTH_CONNECT) &&
                app.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
        } catch (_: SecurityException) {
            false
        }
        val gatt = GattConnectionInspector.inspect(app)
        lastGattCount = gatt.connectedCount
        val listenerGranted = TeslaNotificationListener.isNotificationAccessGranted(app)
        update {
            it.copy(
                fleet = it.fleet.copy(usage = fleetUsage.snapshot()),
                bluetooth = bt,
                assistant = assistantActive(),
                microphonePermission = granted(Manifest.permission.RECORD_AUDIO),
                bluetoothPermission = granted(Manifest.permission.BLUETOOTH_CONNECT),
                bluetoothScanPermission = granted(Manifest.permission.BLUETOOTH_SCAN),
                notificationPermission = granted(Manifest.permission.POST_NOTIFICATIONS),
                notificationListenerGranted = listenerGranted,
                networkValidated = FleetFrunkController.isNetworkValidated(app),
                proximity = proximityCoordinator.snapshot(notificationListenerConnected, lastGattCount),
            )
        }
        productVoiceLease?.let { lease ->
            productVoiceAllowed(lease.id)?.let(::stopProductVoice)
        }
    }

    fun manualStart(context: Context) {
        if (vehicleVinSaving()) { event("VIN_SAVING"); return }
        if (diagnosticCleanupUncertain || productVoiceLease != null || fleetCommandRunning) {
            event("SESSION_ALREADY_RUNNING")
            return
        }
        if (state.value.serviceActive) { event("SPEECH_TRIAL_MANUAL_BLOCKED"); return }
        if (state.value.speechDiagnosticActive) { event("SPEECH_TRIAL_MANUAL_BLOCKED"); return }
        if (!activityVisible || !granted(Manifest.permission.RECORD_AUDIO)) {
            event("MANUAL_REQUIRES_VISIBLE_UI_AND_MIC_PERMISSION")
            return
        }
        val session = policy.startManual(now()) ?: run { event("SESSION_ALREADY_RUNNING"); return }
        update {
            it.copy(
                session = "수동 마이크 진단",
                sessionId = session.id,
                deadline = session.deadline,
                samples = 0,
                rms = 0.0,
                silenced = null,
            )
        }
        event("MANUAL_SESSION_REQUESTED")
        handler.postDelayed({
            if (policy.accepts(session.id) && microphone == null) stop("FGS_START_TIMEOUT")
        }, 5_000)
        try {
            context.startForegroundService(
                Intent(context, MicrophoneService::class.java).putExtra("session_id", session.id),
            )
        } catch (_: SecurityException) {
            stop("FGS_SECURITY_WHILE_IN_USE_DENIED")
        } catch (_: android.app.ForegroundServiceStartNotAllowedException) {
            stop("FGS_BACKGROUND_START_DENIED")
        } catch (_: Exception) {
            stop("FGS_START_FAILED")
        }
    }

    fun stop(reason: String) {
        val diagnostic = policy.current?.takeIf { it.diagnostic }
        if (diagnostic != null) {
            if (speechDiagnosticId == diagnostic.id) speechDiagnosticCancel?.invoke()
            event(reason)
            return
        }
        val session = policy.current
        if (session != null) {
            policy.finish(session.id)
            microphone?.finishCapture()
        }
        update { it.copy(session = "대기", sessionId = null, deadline = null, stopReason = reason) }
        event(reason)
    }

    fun samples(id: Long, count: Long, rms: Double) {
        if (policy.accepts(id)) update { it.copy(samples = count, rms = rms) }
    }

    fun silenced(id: Long, value: Boolean) {
        if (!policy.accepts(id)) return
        update { it.copy(silenced = value) }
        if (value) stop("INPUT_SILENCED")
    }
}
