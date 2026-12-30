package com.heytesla.app.fleet

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.boltfortesla.teslafleetsdk.TeslaFleetApi
import com.boltfortesla.teslafleetsdk.handshake.KeyNotPairedException
import com.boltfortesla.teslafleetsdk.net.SignedMessagesFaultException
import com.boltfortesla.teslafleetsdk.net.api.vehicle.commands.ErrorResultException
import com.tesla.generated.universalmessage.UniversalMessage.MessageFault_E as MessageFault
import com.boltfortesla.teslafleetsdk.net.api.vehicle.commands.VehicleCommands
import com.boltfortesla.teslafleetsdk.net.api.vehicle.endpoints.VehicleEndpoints
import com.boltfortesla.teslafleetsdk.net.api.vehicle.endpoints.response.VehicleDataResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import retrofit2.HttpException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Tesla Fleet API 직접 호출 컨트롤러 (Bolt SDK 3.1.5 기반, 중계 서버 0대).
 * - 모든 차량 조회/명령에 RetryConfig(maxRetries = 0)을 강제해 타임아웃 중복 실행을 차단한다.
 * - 명령 전 vehicle_data의 drive_state(기어 D/R/N·이동 차단)와 vehicle_state.ft(이미 열림 차단)를 검사한다.
 * - 근접 선조회와 명령 조회가 하나의 5분 깨우기 예산을 공유한다. 선조회 결과로 제어하지 않는다.
 * - 세션 캐시는 암호화 저장소로 영속화해 재시작 후 추가 핸드셰이크를 최소화한다.
 */
internal class FleetFrunkController(
    private val virtualKeyStore: FleetVirtualKeyStore,
    private val oauthClient: FleetOAuthClient,
    private val sessionCacheStore: FleetSessionCacheStore,
    private val isNetworkValidated: () -> Boolean,
    private val nowMs: () -> Long,
    private val onMetric: (FleetMetric) -> Unit = {},
    private val onStage: (FleetStage, String?) -> Unit = { _, _ -> },
    private val sharedHttpClient: OkHttpClient = defaultHttpClient(),
    private val baseUrlInterceptor: Interceptor? = null,
    private val wakePollDelaysMs: List<Long> = DEFAULT_WAKE_POLL_DELAYS_MS,
    private val usageMeter: FleetUsageMeter = FleetUsageMeter(),
    private val onUsageChanged: (FleetUsageSnapshot) -> Unit = {},
) {
    private val commandMutex = Mutex()

    private val wakeLock = Any()
    private var lastWakeUpElapsedMs: Long = Long.MIN_VALUE
    private var preWakeVin: String? = null

    @Volatile
    private var fleetApi: TeslaFleetApi? = null

    private fun invalidateKeySession(): Boolean {
        fleetApi = null
        return sessionCacheStore.save(null)
    }

    suspend fun changeSigningKey(pem: ByteArray?) {
        try {
            commandMutex.withLock {
                synchronized(this@FleetFrunkController) {
                    virtualKeyStore.replace(pem, ::invalidateKeySession)
                }
            }
        } finally {
            pem?.fill(0)
        }
    }

    private fun api(): TeslaFleetApi = fleetApi ?: synchronized(this) {
        fleetApi ?: TeslaFleetApi.newInstance(
            clientPublicKey = virtualKeyStore.publicKeyDerBytes(),
            logger = null,
        ).also { instance ->
            sessionCacheStore.read()?.let { cached ->
                try {
                    instance.loadSessionInfo(cached)
                } catch (_: Exception) {
                    sessionCacheStore.save(null)
                }
            }
            fleetApi = instance
        }
    }

    private fun clientBuilder(): OkHttpClient.Builder = sharedHttpClient.newBuilder().apply {
        baseUrlInterceptor?.let { addInterceptor(it) }
    }

    /** 실제 근접 회차에서만 한 번 선조회한다. 기상 폴링과 제어는 명령 경로 전용이다. */
    suspend fun prepareSession(
        config: FleetConfig,
        vin: String? = null,
        stillCurrent: () -> Boolean = { true },
    ): FleetTokenResult {
        if (!isNetworkValidated()) return FleetTokenResult.TransientFailure("NETWORK_OFFLINE")
        val started = nowMs()
        val result = oauthClient.validAccessToken(config)
        if (result !is FleetTokenResult.Valid) return result
        if (result.refreshed) onMetric(FleetMetric(FleetMetricStep.TOKEN_REFRESH, elapsed(started)))
        if (vin == null || !stillCurrent() || !isNetworkValidated()) return result
        try {
            val session = VehicleReadSession(config, vin, result)
            val state = session.read(stillCurrent)
            if (state is VehicleDataFetch.AuthInvalid) return FleetTokenResult.ReloginRequired(state.reason)
            if (state !is VehicleDataFetch.Failed) return session.token
            if (!state.asleep) return FleetTokenResult.TransientFailure(state.reason)
            if (!stillCurrent() || !isNetworkValidated()) return session.token
            return when (val failure = wakeOnce(session.endpoints, vin, proactive = true)) {
                is VehicleDataFetch.AuthInvalid -> {
                    oauthClient.clearSession(session.token.accessToken)
                    FleetTokenResult.ReloginRequired(failure.reason)
                }
                is VehicleDataFetch.Failed -> FleetTokenResult.TransientFailure(failure.reason)
                else -> session.token
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // 선조회 실패가 독립적으로 진행 중인 음성 회차를 중단하지 않는다.
            return FleetTokenResult.TransientFailure(classifyReason(error))
        }
    }

    private fun vehicleEndpoints(config: FleetConfig, vin: String, accessToken: String) =
        api().vehicleEndpoints(
            vin = vin,
            region = config.region,
            accessToken = accessToken,
            retryConfig = NO_RETRY,
            clientBuilder = clientBuilder(),
        )

    private suspend fun readVehicleData(endpoints: VehicleEndpoints) = run {
        onUsageChanged(usageMeter.record(FleetUsageKind.DATA))
        val started = nowMs()
        endpoints.getVehicleData(
            listOf(VehicleEndpoints.Endpoint.DRIVE_STATE, VehicleEndpoints.Endpoint.VEHICLE_STATE),
        ).also { onMetric(FleetMetric(FleetMetricStep.VEHICLE_DATA, elapsed(started))) }
    }

    /** 진단 화면 전용 1회 읽기 조회. 명령이나 깨우기를 실행하지 않는다. */
    suspend fun queryVehicleState(config: FleetConfig, vin: String): Result<FleetVehicleSnapshot> {
        if (!isNetworkValidated()) return Result.failure(IllegalStateException("NETWORK_OFFLINE"))
        val token = when (val result = oauthClient.validAccessToken(config)) {
            is FleetTokenResult.Valid -> result
            is FleetTokenResult.ReloginRequired -> return Result.failure(IllegalStateException(result.reason))
            is FleetTokenResult.TransientFailure -> return Result.failure(IllegalStateException(result.reason))
        }
        return when (val state = VehicleReadSession(config, vin, token).read()) {
            is VehicleDataFetch.Ready -> Result.success(snapshot(state.data))
            is VehicleDataFetch.Error -> Result.failure(IllegalStateException(state.reason))
        }
    }

    private fun snapshot(response: VehicleDataResponse): FleetVehicleSnapshot {
        val drive = response.driveState
        val vehicleState: VehicleDataResponse.VehicleState? = response.vehicleState
        return FleetVehicleSnapshot(
            driveStatePresent = drive != null,
            shiftState = drive?.shiftState,
            speedPresent = drive?.speed != null,
            moving = drive?.speed?.let { it.trim().toDoubleOrNull() != 0.0 } == true,
            frontTrunkOpen = vehicleState?.let { it.ft != 0 },
            locked = vehicleState?.locked,
            onlineState = response.state,
            observedElapsedMs = nowMs(),
        )
    }

    suspend fun executeCommand(
        intent: VehicleCommandIntent,
        config: FleetConfig,
        vin: String,
        canResync: () -> Boolean = { true },
    ): FleetCommandResult = commandMutex.withLock {
        if (intent != VehicleCommandIntent.FRUNK_OPEN) {
            return@withLock FleetCommandResult.Blocked("UNSUPPORTED_COMMAND")
        }
        if (!isNetworkValidated()) {
            onStage(FleetStage.BLOCKED, "NETWORK_OFFLINE")
            return@withLock FleetCommandResult.Blocked("NETWORK_OFFLINE")
        }

        val totalStarted = nowMs()
        onStage(FleetStage.PREPARING, null)

        val tokenStarted = nowMs()
        val tokenResult = oauthClient.validAccessToken(config)
        val token = when (tokenResult) {
            is FleetTokenResult.Valid -> {
                if (tokenResult.refreshed) {
                    onMetric(FleetMetric(FleetMetricStep.TOKEN_REFRESH, elapsed(tokenStarted)))
                }
                tokenResult
            }
            is FleetTokenResult.ReloginRequired -> {
                onStage(FleetStage.FAILED, tokenResult.reason)
                return@withLock FleetCommandResult.Failed(tokenResult.reason, authInvalid = true)
            }
            is FleetTokenResult.TransientFailure -> {
                onStage(FleetStage.FAILED, tokenResult.reason)
                return@withLock FleetCommandResult.Failed(tokenResult.reason)
            }
        }

        val session = VehicleReadSession(config, vin, token)
        onStage(FleetStage.CHECKING_VEHICLE, null)
        val vehicleData = fetchVehicleDataWithSingleWake(session, vin)
        val data = when (vehicleData) {
            is VehicleDataFetch.Ready -> vehicleData.data
            is VehicleDataFetch.AuthInvalid -> {
                onStage(FleetStage.FAILED, vehicleData.reason)
                return@withLock FleetCommandResult.Failed(vehicleData.reason, authInvalid = true)
            }
            is VehicleDataFetch.Blocked -> {
                onStage(FleetStage.BLOCKED, vehicleData.reason)
                return@withLock FleetCommandResult.Blocked(vehicleData.reason)
            }
            is VehicleDataFetch.Failed -> {
                onStage(FleetStage.FAILED, vehicleData.reason)
                return@withLock FleetCommandResult.Failed(vehicleData.reason)
            }
        }

        val snapshot = snapshot(data)
        val safetyError = evaluateFrunkSafety(data)
        if (safetyError != null) {
            onStage(FleetStage.BLOCKED, safetyError)
            return@withLock FleetCommandResult.Blocked(safetyError, snapshot)
        }

        if (!canResync()) return@withLock FleetCommandResult.Blocked("COMMAND_CANCELED", snapshot)
        onStage(FleetStage.SENDING_COMMAND, null)
        val cmdStarted = nowMs()
        // Bolt SDK 3.1.5 SignedCommandSenderImpl은 429 외의 HTTP 오류(401/403)와 SocketTimeoutException을
        // IllegalStateException으로 덮어쓰므로, OkHttp Interceptor에서 실제 전송 결과를 직접 관측한다.
        val observedTimeout = AtomicBoolean(false)
        val observedHttpStatus = AtomicReference<Int?>(null)
        val observerInterceptor = Interceptor { chain ->
            val request = chain.request()
            try {
                val response = chain.proceed(request)
                if (request.url.encodedPath.endsWith("/signed_command") && !response.isSuccessful) {
                    observedHttpStatus.set(response.code)
                }
                response
            } catch (e: IOException) {
                if (request.url.encodedPath.endsWith("/signed_command") &&
                    (e is SocketTimeoutException || e is InterruptedIOException)
                ) {
                    observedTimeout.set(true)
                }
                throw e
            }
        }
        val commands = api().vehicleCommands(
            vin = vin,
            sharedSecretFetcher = virtualKeyStore,
            commandProtocolSupported = true,
            region = config.region,
            accessToken = session.token.accessToken,
            retryConfig = NO_RETRY,
            clientBuilder = clientBuilder().addInterceptor(observerInterceptor),
        )
        suspend fun sendFront(started: Long) = run {
            currentCoroutineContext().ensureActive()
            onUsageChanged(usageMeter.record(FleetUsageKind.COMMAND))
            commands.actuateTrunk(VehicleCommands.Trunk.FRONT).also {
                onMetric(FleetMetric(FleetMetricStep.SIGNED_COMMAND, elapsed(started)))
            }
        }

        var result = sendFront(cmdStarted)
        // SDK의 recoverSession 이후 명시적 세션 거절만 같은 commands로 한 번 재서명한다.
        if (result.exceptionOrNull().isResyncFault() && !observedTimeout.get() &&
            observedHttpStatus.get() == null && isNetworkValidated() && canResync()
        ) {
            result = sendFront(nowMs())
            if (result.exceptionOrNull().isResyncFault()) {
                synchronized(this@FleetFrunkController) { invalidateKeySession() }
            }
        }

        return@withLock result.fold(
            onSuccess = {
                persistSessionCache()
                val totalMs = elapsed(totalStarted)
                onMetric(FleetMetric(FleetMetricStep.FRUNK_TOTAL, totalMs))
                onStage(FleetStage.ACKNOWLEDGED, null)
                FleetCommandResult.Acknowledged(totalMs, snapshot)
            },
            onFailure = { error ->
                val httpCode = observedHttpStatus.get() ?: httpStatusCode(error)
                when {
                    httpCode == 401 || httpCode == 403 -> {
                        oauthClient.clearSession(session.token.accessToken)
                        onStage(FleetStage.FAILED, "AUTH_RELOGIN_REQUIRED")
                        FleetCommandResult.Failed("AUTH_RELOGIN_REQUIRED", authInvalid = true, snapshot = snapshot)
                    }
                    error is KeyNotPairedException -> {
                        onStage(FleetStage.FAILED, "VIRTUAL_KEY_NOT_PAIRED")
                        FleetCommandResult.Failed("VIRTUAL_KEY_NOT_PAIRED", snapshot = snapshot)
                    }
                    observedTimeout.get() || isTimeout(error) -> {
                        // 전송 후 타임아웃은 차량 실행 여부를 알 수 없으므로 자동 재시도하지 않는다.
                        onStage(FleetStage.TIMEOUT_UNKNOWN, "COMMAND_TIMEOUT_UNKNOWN")
                        FleetCommandResult.TimeoutUnknown(elapsed(totalStarted), snapshot)
                    }
                    httpCode != null -> {
                        val reason = "FLEET_HTTP_$httpCode"
                        onStage(FleetStage.FAILED, reason)
                        FleetCommandResult.Failed(reason, snapshot = snapshot)
                    }
                    else -> {
                        val reason = classifyReason(error)
                        onStage(FleetStage.FAILED, reason)
                        FleetCommandResult.Failed(reason, snapshot = snapshot)
                    }
                }
            },
        )
    }

    private sealed interface VehicleDataFetch {
        data class Ready(val data: VehicleDataResponse) : VehicleDataFetch
        sealed interface Error : VehicleDataFetch { val reason: String }
        data class AuthInvalid(override val reason: String = "AUTH_RELOGIN_REQUIRED") : Error
        data class Blocked(override val reason: String) : Error
        data class Failed(override val reason: String, val asleep: Boolean = false) : Error
    }

    /** 최초 조회와 기상 확인 전체에 갱신 기회 하나만 부여한다. wake_up과 서명 명령은 재실행하지 않는다. */
    private inner class VehicleReadSession(
        private val config: FleetConfig,
        private val vin: String,
        initial: FleetTokenResult.Valid,
    ) {
        var token = initial
            private set
        var endpoints = vehicleEndpoints(config, vin, initial.accessToken)
            private set
        private var refreshAttempted = false

        private suspend fun invalidate(): VehicleDataFetch.AuthInvalid {
            oauthClient.clearSession(token.accessToken)
            return VehicleDataFetch.AuthInvalid()
        }

        suspend fun read(stillCurrent: () -> Boolean = { true }): VehicleDataFetch {
            var response = readVehicleData(endpoints)
            currentCoroutineContext().ensureActive()
            if (!stillCurrent()) return VehicleDataFetch.Blocked("PREPARATION_ENDED")
            if (httpStatusCode(response.exceptionOrNull()) == 401 && !refreshAttempted) {
                refreshAttempted = true
                val started = nowMs()
                val refreshed = oauthClient.validAccessToken(
                    config, forceRefresh = true, rejectedAccessToken = token.accessToken,
                )
                when (refreshed) {
                    is FleetTokenResult.ReloginRequired -> return invalidate()
                    is FleetTokenResult.TransientFailure -> return VehicleDataFetch.Failed(refreshed.reason)
                    is FleetTokenResult.Valid -> {
                        if (refreshed.refreshed) onMetric(FleetMetric(FleetMetricStep.TOKEN_REFRESH, elapsed(started)))
                        token = refreshed
                    }
                }
                if (!stillCurrent()) return VehicleDataFetch.Blocked("PREPARATION_ENDED")
                if (!isNetworkValidated()) return VehicleDataFetch.Failed("NETWORK_OFFLINE")
                endpoints = vehicleEndpoints(config, vin, token.accessToken)
                response = readVehicleData(endpoints)
                currentCoroutineContext().ensureActive()
                if (!stillCurrent()) return VehicleDataFetch.Blocked("PREPARATION_ENDED")
            }
            val error = response.exceptionOrNull()
            if (error != null) {
                if (isAuthError(error)) return invalidate()
                return VehicleDataFetch.Failed(classifyReason(error), asleep = isVehicleAsleep(error))
            }
            val data = response.getOrNull()?.response ?: return VehicleDataFetch.Failed("VEHICLE_DATA_EMPTY")
            return VehicleDataFetch.Ready(data)
        }
    }

    /** HTTP 대기 전에 예산을 예약한다. null이면 같은 차량의 기상 확인으로 진행할 수 있다. */
    private suspend fun wakeOnce(endpoints: VehicleEndpoints, vin: String, proactive: Boolean): VehicleDataFetch? {
        currentCoroutineContext().ensureActive()
        val usage: FleetUsageSnapshot
        val started = synchronized(wakeLock) {
            val now = nowMs()
            if (lastWakeUpElapsedMs != Long.MIN_VALUE) {
                val age = now - lastWakeUpElapsedMs
                if (age < WAKE_COOLDOWN_MS) {
                    if (!proactive && preWakeVin == vin && age in 0L until WAKE_IN_FLIGHT_WINDOW_MS) return null
                    return VehicleDataFetch.Blocked("WAKE_COOLDOWN_ACTIVE")
                }
            }
            usage = if (proactive) {
                usageMeter.tryRecordProactiveWake() ?: return VehicleDataFetch.Blocked("PROACTIVE_WAKE_PAUSED")
            } else usageMeter.record(FleetUsageKind.WAKE)
            lastWakeUpElapsedMs = now
            preWakeVin = if (proactive) vin else null
            now
        }
        var accepted = false
        try {
            onUsageChanged(usage)
            val result = endpoints.wakeUp()
            accepted = result.isSuccess
            val error = result.exceptionOrNull() ?: return null
            return if (isAuthError(error)) VehicleDataFetch.AuthInvalid("AUTH_RELOGIN_REQUIRED")
            else VehicleDataFetch.Failed("WAKE_UP_FAILED")
        } finally {
            if (!accepted && proactive) synchronized(wakeLock) {
                if (lastWakeUpElapsedMs == started) preWakeVin = null
            }
            onMetric(FleetMetric(FleetMetricStep.WAKE_UP, elapsed(started)))
        }
    }

    private suspend fun fetchVehicleDataWithSingleWake(session: VehicleReadSession, vin: String): VehicleDataFetch {
        val first = session.read()
        if (first !is VehicleDataFetch.Failed || !first.asleep) return first
        onStage(FleetStage.WAKING_VEHICLE, null)
        wakeOnce(session.endpoints, vin, proactive = false)?.let {
            if (it is VehicleDataFetch.AuthInvalid) oauthClient.clearSession(session.token.accessToken)
            return it
        }
        for (waitMs in wakePollDelaysMs) {
            if (waitMs > 0L) delay(waitMs)
            val polled = session.read()
            if (polled !is VehicleDataFetch.Failed || !polled.asleep) return polled
        }
        return VehicleDataFetch.Failed("VEHICLE_WAKE_TIMEOUT")
    }

    private fun persistSessionCache() {
        try {
            val serialized = api().saveSessionInfo()
            if (serialized.isNotBlank()) {
                sessionCacheStore.save(serialized)
            }
        } catch (_: Exception) {
            // 세션 캐시 저장 실패는 이미 완료된 명령 결과를 덮지 않는다.
        }
    }

    private fun elapsed(started: Long): Long = (nowMs() - started).coerceAtLeast(0L)

    companion object {
        const val WAKE_COOLDOWN_MS = 5L * 60_000L
        const val WAKE_IN_FLIGHT_WINDOW_MS = 30_000L
        val NO_RETRY = TeslaFleetApi.RetryConfig(maxRetries = 0)
        val DEFAULT_WAKE_POLL_DELAYS_MS = listOf(1_500L, 2_000L, 2_000L, 2_500L)

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
            .connectTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()

        fun isNetworkValidated(context: Context): Boolean = try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            false
        }

        /**
         * Fleet API vehicle_data 기반 프렁크 개방 안전 검사:
         * - drive_state 누락 차단
         * - shift_state가 D/R/N이면 차단 (P 또는 정차 무탑승 null만 허용)
         * - speed > 0이면 차단
         * - ft != 0(이미 열림)이면 중복 개방 차단
         */
        internal fun evaluateFrunkSafety(data: VehicleDataResponse): String? {
            val drive = data.driveState ?: return "DRIVE_STATE_UNAVAILABLE"
            val shift = drive.shiftState?.trim()?.uppercase()
            if (shift != null && shift != "P") {
                return "GEAR_NOT_PARK"
            }
            val speed = drive.speed?.trim()?.toDoubleOrNull()
            if (drive.speed != null && speed != 0.0) {
                return "VEHICLE_MOVING"
            }
            if (shift == null) return "DRIVE_STATE_UNAVAILABLE"
            val vehicleState: VehicleDataResponse.VehicleState? = data.vehicleState
            if (vehicleState == null) return "VEHICLE_STATE_UNAVAILABLE"
            if (vehicleState.ft != 0) {
                return "FRUNK_ALREADY_OPEN"
            }
            return null
        }

        private fun httpStatusCode(error: Throwable?): Int? {
            var cursor: Throwable? = error
            while (cursor != null) {
                // Bolt의 UnrecoverableHttpException도 HttpException을 상속한다.
                if (cursor is HttpException) return cursor.code()
                cursor = cursor.cause
            }
            return null
        }

        private fun isAuthError(error: Throwable): Boolean =
            httpStatusCode(error).let { it == 401 || it == 403 }

        private fun isVehicleAsleep(error: Throwable): Boolean =
            httpStatusCode(error) == 408 ||
                error.javaClass.simpleName == "VehicleTemporarilyUnavailableException"

        private fun isTimeout(error: Throwable): Boolean {
            var cursor: Throwable? = error
            while (cursor != null) {
                if (cursor is SocketTimeoutException) return true
                cursor = cursor.cause
            }
            return false
        }

        private fun Throwable?.isResyncFault(): Boolean = this is SignedMessagesFaultException && when (fault) {
            MessageFault.MESSAGEFAULT_ERROR_INCORRECT_EPOCH,
            MessageFault.MESSAGEFAULT_ERROR_TIME_EXPIRED,
            MessageFault.MESSAGEFAULT_ERROR_INVALID_TOKEN_OR_COUNTER,
            MessageFault.MESSAGEFAULT_ERROR_INVALID_SIGNATURE -> true
            else -> false
        }

        internal fun classifyReason(error: Throwable?): String {
            if (error == null) return "FLEET_UNKNOWN_ERROR"
            if (error.javaClass.simpleName == "VehicleTemporarilyUnavailableException") return "VEHICLE_ASLEEP"
            httpStatusCode(error)?.let { return "FLEET_HTTP_$it" }
            return when (error) {
                is KeyNotPairedException -> "VIRTUAL_KEY_NOT_PAIRED"
                is SignedMessagesFaultException -> error.fault.fleetReason()
                is ErrorResultException.ActionFailureException -> "FLEET_ACTION_FAILED"
                is ErrorResultException.VehicleSecurityFailureException -> "FLEET_SECURITY_FAILED"
                is ErrorResultException.InfotainmentFailureException -> "FLEET_INFOTAINMENT_FAILED"
                is SocketTimeoutException -> "COMMAND_TIMEOUT_UNKNOWN"
                is IOException -> "FLEET_NETWORK_ERROR"
                else -> "FLEET_COMMAND_FAILED"
            }
        }
    }
}
