package com.heytesla.app.fleet

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.boltfortesla.teslafleetsdk.TeslaFleetApi
import com.boltfortesla.teslafleetsdk.handshake.KeyNotPairedException
import com.boltfortesla.teslafleetsdk.net.api.vehicle.commands.VehicleCommands
import com.boltfortesla.teslafleetsdk.net.api.vehicle.endpoints.VehicleEndpoints
import com.boltfortesla.teslafleetsdk.net.api.vehicle.endpoints.response.VehicleDataResponse
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.OkHttpClient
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
 * - wake_up은 명령 확정 후 차량이 수면/오프라인일 때만 5분 쿨다운당 최대 1회 수행한다.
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
) {
    private val commandMutex = Mutex()

    @Volatile
    private var lastWakeUpElapsedMs: Long = Long.MIN_VALUE

    @Volatile
    private var fleetApi: TeslaFleetApi? = null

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

    /**
     * 근접 진입 시 음성 준비와 병렬로 토큰 사전 갱신만 수행한다.
     * 단순 통과 시 불필요한 비용($0.02/회)과 배터리를 막기 위해 wake_up은 호출하지 않는다.
     */
    suspend fun prepareSession(config: FleetConfig): FleetTokenResult {
        if (!isNetworkValidated()) return FleetTokenResult.TransientFailure("NETWORK_OFFLINE")
        val started = nowMs()
        val result = oauthClient.validAccessToken(config)
        if (result is FleetTokenResult.Valid && result.refreshed) {
            onMetric(FleetMetric(FleetMetricStep.TOKEN_REFRESH, elapsed(started)))
        }
        return result
    }

    /** 진단 화면 전용 1회 읽기 조회. 명령이나 깨우기를 실행하지 않는다. */
    suspend fun queryVehicleState(config: FleetConfig, vin: String): Result<FleetVehicleSnapshot> {
        if (!isNetworkValidated()) return Result.failure(IllegalStateException("NETWORK_OFFLINE"))
        val tokenResult = oauthClient.validAccessToken(config)
        val accessToken = when (tokenResult) {
            is FleetTokenResult.Valid -> tokenResult.accessToken
            is FleetTokenResult.ReloginRequired -> return Result.failure(IllegalStateException(tokenResult.reason))
            is FleetTokenResult.TransientFailure -> return Result.failure(IllegalStateException(tokenResult.reason))
        }
        val started = nowMs()
        val endpoints = api().vehicleEndpoints(
            vin = vin,
            region = config.region,
            accessToken = accessToken,
            retryConfig = NO_RETRY,
            clientBuilder = clientBuilder(),
        )
        val dataResult = endpoints.getVehicleData(
            listOf(VehicleEndpoints.Endpoint.DRIVE_STATE, VehicleEndpoints.Endpoint.VEHICLE_STATE),
        )
        onMetric(FleetMetric(FleetMetricStep.VEHICLE_DATA, elapsed(started)))
        val body = dataResult.getOrElse { return Result.failure(mapFailure(it)) }
        val response = body.response ?: return Result.failure(IllegalStateException("VEHICLE_DATA_EMPTY"))
        val vehicleState: VehicleDataResponse.VehicleState? = response.vehicleState
        return Result.success(
            FleetVehicleSnapshot(
                shiftState = response.driveState?.shiftState,
                speed = response.driveState?.speed,
                frontTrunkOpen = vehicleState?.let { it.ft != 0 },
                locked = vehicleState?.locked,
                onlineState = response.state,
                observedElapsedMs = nowMs(),
            ),
        )
    }

    suspend fun executeCommand(
        intent: VehicleCommandIntent,
        config: FleetConfig,
        vin: String,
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
        val accessToken = when (tokenResult) {
            is FleetTokenResult.Valid -> {
                if (tokenResult.refreshed) {
                    onMetric(FleetMetric(FleetMetricStep.TOKEN_REFRESH, elapsed(tokenStarted)))
                }
                tokenResult.accessToken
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

        val endpoints = api().vehicleEndpoints(
            vin = vin,
            region = config.region,
            accessToken = accessToken,
            retryConfig = NO_RETRY,
            clientBuilder = clientBuilder(),
        )

        onStage(FleetStage.CHECKING_VEHICLE, null)
        val vehicleData = fetchVehicleDataWithSingleWake(endpoints)
        val data = when (vehicleData) {
            is VehicleDataFetch.Ready -> vehicleData.data
            is VehicleDataFetch.AuthInvalid -> {
                oauthClient.clearSession()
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

        val safetyError = evaluateFrunkSafety(data)
        if (safetyError != null) {
            onStage(FleetStage.BLOCKED, safetyError)
            return@withLock FleetCommandResult.Blocked(safetyError)
        }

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
            accessToken = accessToken,
            retryConfig = NO_RETRY,
            clientBuilder = clientBuilder().addInterceptor(observerInterceptor),
        )
        val result = commands.actuateTrunk(VehicleCommands.Trunk.FRONT)
        onMetric(FleetMetric(FleetMetricStep.SIGNED_COMMAND, elapsed(cmdStarted)))

        return@withLock result.fold(
            onSuccess = {
                persistSessionCache()
                val totalMs = elapsed(totalStarted)
                onMetric(FleetMetric(FleetMetricStep.FRUNK_TOTAL, totalMs))
                onStage(FleetStage.ACKNOWLEDGED, null)
                FleetCommandResult.Acknowledged(
                    totalMs = totalMs,
                    shiftState = data.driveState?.shiftState ?: SHIFT_PARKED_IDLE,
                )
            },
            onFailure = { error ->
                val httpCode = observedHttpStatus.get() ?: httpStatusCode(error)
                when {
                    httpCode == 401 || httpCode == 403 -> {
                        oauthClient.clearSession()
                        onStage(FleetStage.FAILED, "AUTH_RELOGIN_REQUIRED")
                        FleetCommandResult.Failed("AUTH_RELOGIN_REQUIRED", authInvalid = true)
                    }
                    error is KeyNotPairedException -> {
                        onStage(FleetStage.FAILED, "VIRTUAL_KEY_NOT_PAIRED")
                        FleetCommandResult.Failed("VIRTUAL_KEY_NOT_PAIRED")
                    }
                    observedTimeout.get() || isTimeout(error) -> {
                        // 전송 후 타임아웃은 차량 실행 여부를 알 수 없으므로 자동 재시도하지 않는다.
                        onStage(FleetStage.TIMEOUT_UNKNOWN, "COMMAND_TIMEOUT_UNKNOWN")
                        FleetCommandResult.TimeoutUnknown(elapsed(totalStarted))
                    }
                    httpCode != null -> {
                        val reason = "FLEET_HTTP_$httpCode"
                        onStage(FleetStage.FAILED, reason)
                        FleetCommandResult.Failed(reason)
                    }
                    else -> {
                        val reason = classifyReason(error)
                        onStage(FleetStage.FAILED, reason)
                        FleetCommandResult.Failed(reason)
                    }
                }
            },
        )
    }

    private sealed interface VehicleDataFetch {
        data class Ready(val data: VehicleDataResponse) : VehicleDataFetch
        data class AuthInvalid(val reason: String) : VehicleDataFetch
        data class Blocked(val reason: String) : VehicleDataFetch
        data class Failed(val reason: String) : VehicleDataFetch
    }

    private suspend fun fetchVehicleDataWithSingleWake(endpoints: VehicleEndpoints): VehicleDataFetch {
        val started = nowMs()
        val first = endpoints.getVehicleData(
            listOf(VehicleEndpoints.Endpoint.DRIVE_STATE, VehicleEndpoints.Endpoint.VEHICLE_STATE),
        )
        onMetric(FleetMetric(FleetMetricStep.VEHICLE_DATA, elapsed(started)))
        first.getOrNull()?.response?.let { return VehicleDataFetch.Ready(it) }

        val firstError = first.exceptionOrNull()
        if (firstError != null && isAuthError(firstError)) {
            return VehicleDataFetch.AuthInvalid("AUTH_RELOGIN_REQUIRED")
        }
        if (firstError == null || !isVehicleAsleep(firstError)) {
            return VehicleDataFetch.Failed(classifyReason(firstError))
        }

        // 수면/오프라인 차량: 5분 쿨다운당 최대 1회 wake_up
        val now = nowMs()
        if (lastWakeUpElapsedMs != Long.MIN_VALUE && now - lastWakeUpElapsedMs in 0L until WAKE_COOLDOWN_MS) {
            return VehicleDataFetch.Blocked("WAKE_COOLDOWN_ACTIVE")
        }
        onStage(FleetStage.WAKING_VEHICLE, null)
        lastWakeUpElapsedMs = now
        val wakeStarted = nowMs()
        val wakeResult = endpoints.wakeUp()
        onMetric(FleetMetric(FleetMetricStep.WAKE_UP, elapsed(wakeStarted)))
        val wakeError = wakeResult.exceptionOrNull()
        if (wakeError != null) {
            return if (isAuthError(wakeError)) VehicleDataFetch.AuthInvalid("AUTH_RELOGIN_REQUIRED")
            else VehicleDataFetch.Failed("WAKE_UP_FAILED")
        }

        for (waitMs in wakePollDelaysMs) {
            if (waitMs > 0L) delay(waitMs)
            val pollStarted = nowMs()
            val polled = endpoints.getVehicleData(
                listOf(VehicleEndpoints.Endpoint.DRIVE_STATE, VehicleEndpoints.Endpoint.VEHICLE_STATE),
            )
            onMetric(FleetMetric(FleetMetricStep.VEHICLE_DATA, elapsed(pollStarted)))
            polled.getOrNull()?.response?.let { return VehicleDataFetch.Ready(it) }
            val pollError = polled.exceptionOrNull()
            if (pollError != null && isAuthError(pollError)) {
                return VehicleDataFetch.AuthInvalid("AUTH_RELOGIN_REQUIRED")
            }
            if (pollError != null && !isVehicleAsleep(pollError)) {
                return VehicleDataFetch.Failed(classifyReason(pollError))
            }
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
        const val SHIFT_PARKED_IDLE = "PARKED_IDLE"
        val NO_RETRY = TeslaFleetApi.RetryConfig(maxRetries = 0)
        val DEFAULT_WAKE_POLL_DELAYS_MS = listOf(2_000L, 3_000L, 4_000L)

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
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
            if (speed != null && speed > 0.0) {
                return "VEHICLE_MOVING"
            }
            val vehicleState: VehicleDataResponse.VehicleState? = data.vehicleState
            if (vehicleState != null && vehicleState.ft != 0) {
                return "FRUNK_ALREADY_OPEN"
            }
            return null
        }

        private fun httpStatusCode(error: Throwable?): Int? {
            var cursor: Throwable? = error
            while (cursor != null) {
                if (cursor.javaClass.name == "retrofit2.HttpException") {
                    return try {
                        cursor.javaClass.getMethod("code").invoke(cursor) as? Int
                    } catch (_: Exception) {
                        null
                    }
                }
                cursor = cursor.cause
            }
            return null
        }

        private fun isAuthError(error: Throwable): Boolean =
            httpStatusCode(error).let { it == 401 || it == 403 }

        private fun isVehicleAsleep(error: Throwable): Boolean =
            httpStatusCode(error).let { it == 408 || it == 503 } ||
                error.javaClass.simpleName == "VehicleTemporarilyUnavailableException"

        private fun isTimeout(error: Throwable): Boolean {
            var cursor: Throwable? = error
            while (cursor != null) {
                if (cursor is SocketTimeoutException) return true
                cursor = cursor.cause
            }
            return false
        }

        private fun classifyReason(error: Throwable?): String {
            if (error == null) return "FLEET_UNKNOWN_ERROR"
            httpStatusCode(error)?.let { return "FLEET_HTTP_$it" }
            return when (error) {
                is KeyNotPairedException -> "VIRTUAL_KEY_NOT_PAIRED"
                is SocketTimeoutException -> "COMMAND_TIMEOUT_UNKNOWN"
                is IOException -> "FLEET_NETWORK_ERROR"
                else -> "FLEET_COMMAND_FAILED"
            }
        }

        private fun mapFailure(error: Throwable): IllegalStateException =
            IllegalStateException(classifyReason(error))
    }
}
