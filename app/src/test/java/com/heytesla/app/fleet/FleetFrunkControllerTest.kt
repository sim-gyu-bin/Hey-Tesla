package com.heytesla.app.fleet

import com.boltfortesla.teslafleetsdk.TeslaFleetApi
import com.boltfortesla.teslafleetsdk.net.api.vehicle.commands.ErrorResultException
import com.boltfortesla.teslafleetsdk.net.api.vehicle.commands.UnrecoverableHttpException
import com.boltfortesla.teslafleetsdk.net.api.vehicle.commands.VehicleTemporarilyUnavailableException
import com.google.protobuf.ByteString
import com.tesla.generated.signatures.Signatures
import com.tesla.generated.universalmessage.UniversalMessage
import com.tesla.generated.universalmessage.UniversalMessage.MessageFault_E as MessageFault
import com.tesla.generated.vcsec.Vcsec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import retrofit2.Response
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.KeyAgreement
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 실제 Bolt Tesla Fleet SDK 3.1.5 + MockWebServer 기반 통합 테스트.
 * - 실제 EC P-256 핸드셰이크, HMAC-SHA256 서명, vehicle_data 안전 게이트, wake_up 쿨다운,
 *   RetryConfig(maxRetries=0) 타임아웃 무재시도, 세션 캐시 재사용을 검증한다.
 */
class FleetFrunkControllerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var appKeyPair: KeyPair
    private lateinit var vehicleKeyPair: KeyPair
    private lateinit var virtualKeyStore: FleetVirtualKeyStore
    private lateinit var tokenStore: FleetTokenStore
    private lateinit var sessionStore: FleetSessionCacheStore
    private var now = 100_000L
    private var wallClock = 1_700_000_000_000L
    private var online = true

    private val vin = "5YJ3E1EA7KF000000"
    private val config = FleetConfig(
        clientId = "client-id-12345678",
        clientSecret = "client-secret-12345678",
        domain = "owner.example.com",
        region = TeslaFleetApi.Region.NA_APAC,
    )

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        appKeyPair = generateFull32ByteP256Pair()
        vehicleKeyPair = generateFull32ByteP256Pair()
        virtualKeyStore = FleetVirtualKeyStore(appKeyPair)
        val aesKey1 = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val aesKey2 = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val root = tempFolder.newFolder("fleet")
        tokenStore = FleetTokenStore(root, { aesKey1 }, {})
        sessionStore = FleetSessionCacheStore(root, { aesKey2 }, {})
        tokenStore.save(FleetTokens("valid-access-token", "valid-refresh-token", wallClock + 3_600_000L))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun redirectInterceptor(): Interceptor = Interceptor { chain ->
        val original = chain.request()
        val target = server.url(original.url.encodedPath + (original.url.encodedQuery?.let { "?$it" } ?: ""))
        chain.proceed(original.newBuilder().url(target).build())
    }

    private fun newController(
        httpClient: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(400, TimeUnit.MILLISECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build(),
        metrics: MutableList<FleetMetric> = mutableListOf(),
        usage: FleetUsageMeter = FleetUsageMeter(),
        onUsageChanged: (FleetUsageSnapshot) -> Unit = {},
    ): FleetFrunkController {
        val oauth = FleetOAuthClient(
            tokenStore = tokenStore,
            httpClient = httpClient,
            wallClockMs = { wallClock },
            tokenUrlOverride = server.url("/oauth2/v3/token").toString(),
            fleetBaseUrlOverride = server.url("").toString().trimEnd('/'),
        )
        return FleetFrunkController(
            virtualKeyStore = virtualKeyStore,
            oauthClient = oauth,
            sessionCacheStore = sessionStore,
            isNetworkValidated = { online },
            nowMs = { now },
            onMetric = { metrics += it },
            sharedHttpClient = httpClient,
            baseUrlInterceptor = redirectInterceptor(),
            wakePollDelaysMs = listOf(10L, 10L),
            usageMeter = usage,
            onUsageChanged = onUsageChanged,
        )
    }

    @Test
    fun fleetClientAllowsVehicleTimeoutButDoesNotRetryTransportFailures() {
        val client = FleetFrunkController.defaultHttpClient()
        assertEquals(10_000, client.connectTimeoutMillis)
        assertEquals(10_000, client.writeTimeoutMillis)
        assertEquals(20_000, client.readTimeoutMillis)
        assertEquals(30_000, client.callTimeoutMillis)
        assertTrue(!client.retryOnConnectionFailure)
    }

    private fun refreshedToken() = MockResponse().setBody(
        """{"access_token":"rotated","refresh_token":"next","expires_in":3600}""",
    )

    @Test
    fun firstRead401RefreshesOnceAndSignsOnlyWithNewToken() = runBlocking {
        var reads = 0
        var refreshes = 0
        var frunks = 0
        val usage = FleetUsageMeter()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/oauth2/v3/token" -> { refreshes++; refreshedToken() }
                    path.contains("/vehicle_data") && ++reads == 1 -> MockResponse().setResponseCode(401)
                    request.getHeader("Authorization") != "Bearer rotated" -> MockResponse().setResponseCode(401)
                    path.contains("/vehicle_data") -> MockResponse().setBody(vehicleDataJson("P", "0", 0))
                    path.endsWith("/fleet_status") -> fleetStatusResponse()
                    path.endsWith("/signed_command") -> handleSignedCommand(request, {}, { frunks++ })
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val controller = newController(usage = usage)
        val result = controller.executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertTrue(result is FleetCommandResult.Acknowledged)
        assertEquals(1, refreshes)
        assertEquals(2, reads)
        assertEquals(1, frunks)
        assertEquals(2, usage.snapshot().dataCount)
        assertEquals(1, usage.snapshot().commandCount)
        assertEquals(0.005, usage.snapshot().estimatedUsd, 1e-9)
    }

    @Test
    fun repeatedRead401ClearsTokensAndStopsBeforeCommand() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(refreshedToken())
        server.enqueue(MockResponse().setResponseCode(401))
        val controller = newController()
        val result = controller.executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertTrue(result is FleetCommandResult.Failed && result.authInvalid)
        assertEquals("AUTH_RELOGIN_REQUIRED", result.diagnostic.reason)
        assertTrue(tokenStore.read() == null)
        assertEquals(3, server.requestCount)
        assertTrue(server.takeRequest().path.orEmpty().contains("/vehicle_data"))
        assertEquals("/oauth2/v3/token", server.takeRequest().path)
        assertTrue(server.takeRequest().path.orEmpty().contains("/vehicle_data"))
    }

    @Test
    fun diagnosticReadRefreshesButDoesNotWakeAndFailedRefreshRequiresLogin() = runBlocking {
        val controller = newController()
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(refreshedToken())
        server.enqueue(asleep())
        assertEquals("FLEET_HTTP_408", controller.queryVehicleState(config, vin).exceptionOrNull()?.message)
        assertEquals(3, server.requestCount)
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"invalid_grant"}"""))
        assertEquals("AUTH_RELOGIN_REQUIRED", controller.queryVehicleState(config, vin).exceptionOrNull()?.message)
        assertTrue(tokenStore.read() == null)
        assertEquals(5, server.requestCount)
    }

    @Test
    fun preflightRefreshesReadOnlyAndDoesNotRetryForbiddenOrWake() = runBlocking {
        val controller = newController()
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(refreshedToken())
        server.enqueue(asleep())
        server.enqueue(MockResponse().setResponseCode(403))
        assertTrue(controller.prepareSession(config, vin) is FleetTokenResult.ReloginRequired)
        assertEquals(4, server.requestCount)
        assertTrue(server.takeRequest().path.orEmpty().contains("/vehicle_data"))
        assertEquals("/oauth2/v3/token", server.takeRequest().path)
        assertTrue(server.takeRequest().path.orEmpty().contains("/vehicle_data"))
        assertTrue(server.takeRequest().path.orEmpty().endsWith("/wake_up"))
    }

    @Test
    fun read403NeverRefreshesOrSendsCommand() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403))
        val result = newController().executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertEquals("AUTH_RELOGIN_REQUIRED", result.diagnostic.reason)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun transientRefreshFailureRetainsSessionWithoutCommand() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(503))
        val result = newController().executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertEquals("TOKEN_HTTP_503", result.diagnostic.reason)
        assertTrue(tokenStore.read() != null)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun wakePoll401RetriesOnlyTheReadAndCannotRefreshTwice() = runBlocking {
        val usage = FleetUsageMeter()
        server.enqueue(asleep())
        server.enqueue(waking())
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(refreshedToken())
        server.enqueue(asleep())
        server.enqueue(MockResponse().setResponseCode(401))
        val result = newController(usage = usage).executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertEquals("AUTH_RELOGIN_REQUIRED", result.diagnostic.reason)
        assertEquals(6, server.requestCount)
        assertEquals(4, usage.snapshot().dataCount)
        assertEquals(1, usage.snapshot().wakeCount)
        assertEquals(0, usage.snapshot().commandCount)
        assertTrue(tokenStore.read() == null)
    }

    @Test
    fun reachingCapOnPrepareReadDoesNotSpendWakeOrCooldownBeforeActualCommand() = runBlocking {
        var reads = 0
        var wakes = 0
        var commands = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path.orEmpty().contains("/vehicle_data") ->
                    if (++reads <= 2) asleep() else MockResponse().setBody(vehicleDataJson("P", "0", 0))
                request.path.orEmpty().endsWith("/wake_up") -> { wakes++; waking() }
                request.path.orEmpty().endsWith("/fleet_status") -> fleetStatusResponse()
                request.path.orEmpty().endsWith("/signed_command") -> handleSignedCommand(request, {}, { commands++ })
                else -> MockResponse().setResponseCode(404)
            }
        }
        val meter = FleetUsageMeter()
        repeat(424) { meter.record(FleetUsageKind.WAKE) }
        repeat(9) { meter.record(FleetUsageKind.DATA) }
        val updates = mutableListOf<FleetUsageSnapshot>()
        val controller = newController(usage = meter, onUsageChanged = { updates += it })
        controller.prepareSession(config, vin)
        assertTrue(updates.single().proactiveWakePaused)
        assertEquals(8.50, updates.single().estimatedUsd, 1e-9)
        assertEquals(0, wakes)
        assertEquals(1, server.requestCount)
        val result = controller.executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertTrue(result is FleetCommandResult.Acknowledged)
        assertEquals(1, wakes)
        assertEquals(1, commands)
        assertEquals(5, updates.size)
        assertEquals(8.525, updates.last().estimatedUsd, 1e-9)
    }

    @Test
    fun signed401CannotTriggerRefreshOrSecondTransmission() = runBlocking {
        var signed = 0
        var refreshes = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path.orEmpty().contains("/vehicle_data") -> MockResponse().setBody(vehicleDataJson("P", "0", 0))
                request.path.orEmpty().endsWith("/fleet_status") -> fleetStatusResponse()
                request.path.orEmpty().endsWith("/signed_command") -> {
                    signed++
                    MockResponse().setResponseCode(401)
                }
                request.path.orEmpty() == "/oauth2/v3/token" -> { refreshes++; refreshedToken() }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val result = newController().executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertEquals("AUTH_RELOGIN_REQUIRED", result.diagnostic.reason)
        assertEquals(1, signed)
        assertEquals(0, refreshes)
    }

    @Test
    fun sdkHttpSubclassAndWrappedCauseKeepStatusWithoutExposingResponse() {
        for (status in listOf(401, 403, 408, 503)) {
            val error = UnrecoverableHttpException(Response.error<Unit>(status, "private body".toResponseBody()))
            assertEquals("FLEET_HTTP_$status", FleetFrunkController.classifyReason(error))
            assertEquals("FLEET_HTTP_$status", FleetFrunkController.classifyReason(IllegalStateException(error)))
        }
        assertEquals("VEHICLE_ASLEEP", FleetFrunkController.classifyReason(VehicleTemporarilyUnavailableException()))
    }

    @Test
    fun diagnostic408DoesNotWakeOrRetry() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(408).setBody("""{"error":"vehicle unavailable"}"""))
        val result = newController().queryVehicleState(config, vin)
        assertEquals("FLEET_HTTP_408", result.exceptionOrNull()?.message)
        assertEquals(1, server.requestCount)
        assertTrue(server.takeRequest().path.orEmpty().contains("/vehicle_data"))
    }

    @Test
    fun missingGearCannotAuthorizeFallbackEvenWhenStopped() = runBlocking {
        server.enqueue(MockResponse().setBody(vehicleDataJson(null, "0", 0)))
        val result = newController().executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertEquals("DRIVE_STATE_UNAVAILABLE", result.diagnostic.reason)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun missingDriveStateIsReportedByQueryAndBlocksBeforeAnySignedCommand() = runBlocking {
        val body = JSONObject(vehicleDataJson(null, null, 0)).apply {
            getJSONObject("response").remove("drive_state")
        }.toString()
        repeat(2) { server.enqueue(MockResponse().setBody(body)) }
        val controller = newController()
        val query = controller.queryVehicleState(config, vin).getOrThrow()
        assertEquals(false, query.driveStatePresent)
        assertEquals(null, query.shiftState)
        assertEquals(false, query.speedPresent)
        assertEquals("online", query.onlineState)
        assertEquals(true, query.locked)
        val result = controller.executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertTrue(result is FleetCommandResult.Blocked)
        assertEquals("DRIVE_STATE_UNAVAILABLE", result.diagnostic.reason)
        assertEquals(false, result.diagnostic.snapshot?.driveStatePresent)
        assertEquals(false, result.diagnostic.snapshot?.frontTrunkOpen)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun failedSignedRequestKeepsOnlyItsOwnPreCommandSnapshot() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path.orEmpty().contains("/vehicle_data") -> MockResponse().setBody(vehicleDataJson("P", "0", 0))
                request.path.orEmpty().endsWith("/fleet_status") -> fleetStatusResponse()
                else -> MockResponse().setResponseCode(403).setBody("private response")
            }
        }
        val result = newController().executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertTrue(result is FleetCommandResult.Failed)
        assertEquals("AUTH_RELOGIN_REQUIRED", result.diagnostic.reason)
        assertEquals("P", result.diagnostic.snapshot?.shiftState)
        assertEquals(true, result.diagnostic.snapshot?.speedPresent)
    }

    @Test
    fun signedFrunkOpenSucceedsAndReusesCachedSessionWithoutSecondHandshake() = runBlocking {
        var handshakes = 0
        var signedFrunks = 0
        server.dispatcher = vehicleDispatcher(
            shiftState = "P",
            onHandshake = { handshakes++ },
            onFrunkCommand = { signedFrunks++ },
        )

        val metrics = mutableListOf<FleetMetric>()
        val controller = newController(metrics = metrics)
        val first = controller.executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertTrue("Expected Acknowledged, got $first", first is FleetCommandResult.Acknowledged)
        assertEquals(null, first.diagnostic.reason)
        assertEquals("P", first.diagnostic.snapshot?.shiftState)
        assertEquals(true, first.diagnostic.snapshot?.driveStatePresent)
        assertEquals(1, handshakes)
        assertEquals(1, signedFrunks)
        assertTrue(metrics.any { it.step == FleetMetricStep.VEHICLE_DATA })
        assertTrue(metrics.any { it.step == FleetMetricStep.SIGNED_COMMAND })
        assertTrue(metrics.any { it.step == FleetMetricStep.FRUNK_TOTAL })
        assertTrue(!sessionStore.read().isNullOrBlank())

        // 새 컨트롤러 인스턴스가 암호화 세션 캐시를 로드하면 추가 핸드셰이크 없이 바로 서명 명령 전송
        val secondController = newController()
        val second = secondController.executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertTrue("Expected second Acknowledged, got $second", second is FleetCommandResult.Acknowledged)
        assertEquals(1, handshakes)
        assertEquals(2, signedFrunks)
    }

    @Test
    fun blocksDrivingGearsMovingAlreadyOpenAndOfflineBeforeAnyCommand() = runBlocking {
        var signedCalls = 0
        for ((shift, speed, ft, expectedReason) in listOf(
            Quad("D", null, 0, "GEAR_NOT_PARK"),
            Quad("R", null, 0, "GEAR_NOT_PARK"),
            Quad("N", null, 0, "GEAR_NOT_PARK"),
            Quad(null, "12", 0, "VEHICLE_MOVING"),
            Quad("P", null, 1, "FRUNK_ALREADY_OPEN"),
        )) {
            server.dispatcher = vehicleDispatcher(
                shiftState = shift,
                speed = speed,
                ft = ft,
                onHandshake = { signedCalls++ },
                onFrunkCommand = { signedCalls++ },
            )
            val res = newController().executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
            assertTrue(res is FleetCommandResult.Blocked)
            assertEquals(expectedReason, res.diagnostic.reason)
            val snapshot = requireNotNull(res.diagnostic.snapshot)
            assertTrue(snapshot.driveStatePresent)
            assertEquals(shift, snapshot.shiftState)
            assertEquals(speed != null, snapshot.speedPresent)
            assertEquals(ft != 0, snapshot.frontTrunkOpen)
        }
        assertEquals(0, signedCalls)

        online = false
        val offline = newController().executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertTrue(offline is FleetCommandResult.Blocked)
        assertEquals("NETWORK_OFFLINE", offline.diagnostic.reason)
        assertEquals(null, offline.diagnostic.snapshot)
    }

    private fun asleep() = MockResponse().setResponseCode(408).setBody("""{"error":"vehicle unavailable"}""")

    private fun waking() = MockResponse().setBody(
        """{"response":{"id":1,"vehicle_id":1,"vin":"$vin","state":"online","access_type":"OWNER","granular_access":{"hide_private":false},"id_s":"1","in_service":false,"calendar_enabled":false}}""",
    )

    @Test
    fun prepareOnlyWakesOnceAndNeverPollsOrSigns() = runBlocking {
        val metrics = mutableListOf<FleetMetric>()
        val controller = newController(metrics = metrics)
        server.enqueue(asleep())
        server.enqueue(waking())
        assertTrue(controller.prepareSession(config, vin) is FleetTokenResult.Valid)
        assertEquals(2, server.requestCount)
        assertTrue(server.takeRequest().path.orEmpty().contains("/vehicle_data"))
        assertTrue(server.takeRequest().path.orEmpty().endsWith("/wake_up"))
        assertEquals(listOf(FleetMetricStep.VEHICLE_DATA, FleetMetricStep.WAKE_UP), metrics.map { it.step })
        now += 30_000L
        server.enqueue(asleep())
        val blocked = controller.executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertEquals("WAKE_COOLDOWN_ACTIVE", blocked.diagnostic.reason)
        assertEquals(3, server.requestCount)
        now += 270_000L
        server.enqueue(asleep())
        server.enqueue(waking())
        controller.prepareSession(config, vin)
        assertEquals(2, metrics.count { it.step == FleetMetricStep.WAKE_UP })
        assertEquals(5, server.requestCount)
    }

    @Test
    fun commandJoinsPreWakeAndChecksFreshParkBeforeSendingExactlyOnce() = runBlocking {
        var reads = 0
        var wakes = 0
        var frunks = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path.orEmpty().contains("/vehicle_data") ->
                    if (++reads <= 2) asleep() else MockResponse().setBody(vehicleDataJson("P", "0", 0))
                request.path.orEmpty().endsWith("/wake_up") -> { wakes++; waking() }
                request.path.orEmpty().endsWith("/fleet_status") -> fleetStatusResponse()
                request.path.orEmpty().endsWith("/signed_command") -> handleSignedCommand(request, {}, { frunks++ })
                else -> MockResponse().setResponseCode(404)
            }
        }
        val controller = newController()
        controller.prepareSession(config, vin)
        now += 29_999L
        val result = controller.executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertTrue(result is FleetCommandResult.Acknowledged)
        assertEquals(3, reads)
        assertEquals(1, wakes)
        assertEquals(1, frunks)
    }

    @Test
    fun pendingWakeHttpResponseDoesNotBlockCommandPollingOrBypassFreshFt() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val wakes = java.util.concurrent.atomic.AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path.orEmpty().contains("/vehicle_data") ->
                    if (reads.incrementAndGet() <= 2) asleep() else MockResponse().setBody(vehicleDataJson("P", "0", 1))
                request.path.orEmpty().endsWith("/wake_up") -> {
                    wakes.incrementAndGet()
                    entered.complete(Unit)
                    release.await(5, TimeUnit.SECONDS)
                    waking()
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val controller = newController(httpClient = OkHttpClient.Builder().readTimeout(6, TimeUnit.SECONDS).build())
        val pending = async { controller.prepareSession(config, vin) }
        try {
            withTimeout(3000) {
                entered.await()
                val result = controller.executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
                assertEquals("FRUNK_ALREADY_OPEN", result.diagnostic.reason)
                assertEquals(1, wakes.get())
                assertEquals(3, reads.get())
                assertTrue(!pending.isCompleted)
            }
        } finally {
            release.countDown()
        }
        assertTrue(pending.await() is FleetTokenResult.Valid)
    }

    @Test
    fun onlinePreparationDoesNotWakeAndItsParkSnapshotCannotAuthorizeLaterDrive() = runBlocking {
        val controller = newController()
        server.enqueue(MockResponse().setBody(vehicleDataJson("P", "0", 0)))
        controller.prepareSession(config, vin)
        assertEquals(1, server.requestCount)
        assertTrue(server.takeRequest().path.orEmpty().contains("/vehicle_data"))
        server.enqueue(MockResponse().setBody(vehicleDataJson("D", "0", 0)))
        val result = controller.executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertEquals("GEAR_NOT_PARK", result.diagnostic.reason)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun missingVehicleStateCannotAuthorizeAfterPreflight() = runBlocking {
        val body = JSONObject(vehicleDataJson("P", "0", 0)).apply {
            getJSONObject("response").remove("vehicle_state")
        }
        server.enqueue(MockResponse().setBody(body.toString()))
        val result = newController().executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertEquals("VEHICLE_STATE_UNAVAILABLE", result.diagnostic.reason)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun noWakeForMissingVinOfflineExpiredLeaseOrGenericServiceFailure() = runBlocking {
        val controller = newController()
        controller.prepareSession(config)
        online = false
        controller.prepareSession(config, vin)
        online = true
        assertEquals(0, server.requestCount)
        server.enqueue(asleep())
        controller.prepareSession(config, vin) { server.requestCount == 0 }
        server.enqueue(MockResponse().setResponseCode(503))
        controller.prepareSession(config, vin)
        assertEquals(2, server.requestCount)
        repeat(2) { assertTrue(server.takeRequest().path.orEmpty().contains("/vehicle_data")) }
    }

    @Test
    fun asleepVehicleWakesOnceAndRespectsFiveMinuteCooldown() = runBlocking {
        var wakes = 0
        var vehicleDataCalls = 0
        var frunkCalls = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.contains("/vehicle_data") -> {
                        vehicleDataCalls++
                        if (vehicleDataCalls == 1 || wakes >= 1 && vehicleDataCalls == 3) {
                            MockResponse().setResponseCode(408).setBody("""{"error":"vehicle unavailable"}""")
                        } else {
                            MockResponse().setResponseCode(200).setBody(vehicleDataJson("P", "0", 0))
                        }
                    }
                    path.endsWith("/wake_up") -> {
                        wakes++
                        waking()
                    }
                    path.endsWith("/fleet_status") -> fleetStatusResponse()
                    path.endsWith("/signed_command") -> handleSignedCommand(request, {}, { frunkCalls++ })
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val controller = newController()
        val first = controller.executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertTrue("Expected Acknowledged after wake, got $first", first is FleetCommandResult.Acknowledged)
        assertEquals(1, wakes)
        assertEquals(1, frunkCalls)

        // 5분 쿨다운 내 재차 408 시 wake_up 재호출 금지
        now += 60_000L
        val second = controller.executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertTrue(second is FleetCommandResult.Blocked)
        assertEquals("WAKE_COOLDOWN_ACTIVE", second.diagnostic.reason)
        assertEquals(null, second.diagnostic.snapshot)
        assertEquals(1, wakes)
    }

    @Test
    fun signingKeyChangesInvalidateMemoryAndDiskSessionsBeforeNextHandshake() = runBlocking {
        val device = appKeyPair
        val aes = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        virtualKeyStore = FleetVirtualKeyStore(device, FleetImportedKeyStore(tempFolder.newFolder()) { aes })
        val controller = newController()
        var handshakes = 0
        suspend fun send(expected: Int) {
            server.dispatcher = vehicleDispatcher("P", onHandshake = { handshakes++ }, onFrunkCommand = {})
            val result = controller.executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
            assertTrue(result is FleetCommandResult.Acknowledged)
            assertEquals(expected, handshakes)
            assertTrue(!sessionStore.read().isNullOrBlank())
        }
        send(1)
        appKeyPair = generateFull32ByteP256Pair()
        controller.changeSigningKey(signingTestPem(appKeyPair.private.encoded))
        assertTrue(sessionStore.read() == null)
        send(2)
        appKeyPair = device
        controller.changeSigningKey(null)
        assertTrue(sessionStore.read() == null)
        send(3)
    }

    private suspend fun seedSession() {
        server.dispatcher = vehicleDispatcher("P", onHandshake = {}, onFrunkCommand = {})
        val result = newController().executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertTrue(result is FleetCommandResult.Acknowledged)
        assertTrue(!sessionStore.read().isNullOrBlank())
    }

    @Test
    fun staleEpochIsResignedOnceAndNewEpochSurvivesControllerRestart() = runBlocking {
        seedSession()
        val epochs = mutableListOf<Int>()
        val usage = FleetUsageMeter()
        var handshakes = 0
        server.dispatcher = vehicleDispatcher("P", onHandshake = { handshakes++ }, onFrunkCommand = {},
            faultFor = { epoch ->
                epochs += epoch
                if (epoch == 7) MessageFault.MESSAGEFAULT_ERROR_INCORRECT_EPOCH else null
            })
        val result = newController(usage = usage).executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertTrue(result is FleetCommandResult.Acknowledged)
        assertEquals(listOf(7, 9), epochs)
        assertEquals(2, usage.snapshot().commandCount)
        val next = newController().executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertTrue(next is FleetCommandResult.Acknowledged)
        assertEquals(listOf(7, 9, 9), epochs)
        assertEquals(0, handshakes)
    }

    @Test
    fun secondExpiredResponseStopsAndDiscardsBothSessionCaches() = runBlocking {
        seedSession()
        var attempts = 0
        val controller = newController()
        server.dispatcher = vehicleDispatcher("P", onHandshake = {}, onFrunkCommand = { attempts++ },
            faultFor = { MessageFault.MESSAGEFAULT_ERROR_TIME_EXPIRED })
        val result = controller.executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertTrue(result is FleetCommandResult.Failed)
        assertEquals("FLEET_FAULT_TIME_EXPIRED", result.diagnostic.reason)
        assertEquals(2, attempts)
        assertTrue(sessionStore.read() == null)
        var handshakes = 0
        server.dispatcher = vehicleDispatcher("P", onHandshake = { handshakes++ }, onFrunkCommand = {})
        val next = controller.executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertTrue(next is FleetCommandResult.Acknowledged)
        assertEquals(1, handshakes)
    }

    @Test
    fun counterAndSignatureRecoverButBusyTimeoutAndEndedApproachNeverResend() = runBlocking {
        for ((fault, allowed, recover) in listOf(
            Triple(MessageFault.MESSAGEFAULT_ERROR_INVALID_TOKEN_OR_COUNTER, true, true),
            Triple(MessageFault.MESSAGEFAULT_ERROR_INVALID_SIGNATURE, true, true),
            Triple(MessageFault.MESSAGEFAULT_ERROR_BUSY, true, false),
            Triple(MessageFault.MESSAGEFAULT_ERROR_TIMEOUT, true, false),
            Triple(MessageFault.MESSAGEFAULT_ERROR_INCORRECT_EPOCH, false, false),
        )) {
            var attempts = 0
            server.dispatcher = vehicleDispatcher("P", onHandshake = {}, onFrunkCommand = { attempts++ },
                faultFor = { if (attempts == 1) fault else null })
            // 최초 전송 뒤 이탈한 경우에만 재서명 차단을 검증한다.
            val result = newController().executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin) {
                attempts == 0 || allowed
            }
            assertEquals(fault.name, if (recover) 2 else 1, attempts)
            assertEquals(recover, result is FleetCommandResult.Acknowledged)
            if (!recover) assertEquals(fault.fleetReason(), result.diagnostic.reason)
        }
    }

    @Test
    fun vehicleErrorsExposeOnlyTheirCategory() {
        for ((error, reason) in listOf(
            ErrorResultException.ActionFailureException("private") to "FLEET_ACTION_FAILED",
            ErrorResultException.VehicleSecurityFailureException(Vcsec.FromVCSECMessage.getDefaultInstance()) to
                "FLEET_SECURITY_FAILED",
            ErrorResultException.InfotainmentFailureException(
                com.tesla.generated.carserver.server.CarServer.Response.getDefaultInstance(),
            ) to "FLEET_INFOTAINMENT_FAILED",
        )) {
            assertEquals(reason, safeFleetReason(FleetFrunkController.classifyReason(error)))
        }
    }

    @Test
    fun timeoutOnSignedCommandNeverRetriesAutomatically() = runBlocking {
        var frunkAttempts = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.contains("/vehicle_data") -> MockResponse().setResponseCode(200).setBody(vehicleDataJson("P", null, 0))
                    path.endsWith("/fleet_status") -> fleetStatusResponse()
                    path.endsWith("/signed_command") -> {
                        val bodyText = request.body.readUtf8()
                        val raw = Base64.getDecoder().decode(JSONObject(bodyText).getString("routable_message"))
                        val msg = UniversalMessage.RoutableMessage.parseFrom(raw)
                        if (msg.hasSessionInfoRequest()) {
                            val b64 = Base64.getEncoder().encodeToString(buildHandshakeResponse(msg))
                            MockResponse().setResponseCode(200).setBody("""{"response":"$b64"}""")
                        } else {
                            frunkAttempts++
                            MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val result = newController().executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)
        assertTrue("Expected TimeoutUnknown, got $result", result is FleetCommandResult.TimeoutUnknown)
        assertEquals("COMMAND_TIMEOUT_UNKNOWN", result.diagnostic.reason)
        assertEquals("P", result.diagnostic.snapshot?.shiftState)
        assertEquals("RetryConfig(maxRetries=0) must send signed_command exactly once", 1, frunkAttempts)
    }

    private data class Quad(val shift: String?, val speed: String?, val ft: Int, val expected: String)

    private fun vehicleDispatcher(
        shiftState: String?,
        speed: String? = null,
        ft: Int = 0,
        onHandshake: () -> Unit,
        onFrunkCommand: () -> Unit,
        faultFor: ((Int) -> MessageFault?)? = null,
    ) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            return when {
                path.contains("/vehicle_data") ->
                    MockResponse().setResponseCode(200).setBody(vehicleDataJson(shiftState, speed, ft))
                path.endsWith("/fleet_status") -> fleetStatusResponse()
                path.endsWith("/signed_command") -> handleSignedCommand(request, onHandshake, onFrunkCommand, faultFor)
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    private fun fleetStatusResponse() = MockResponse().setResponseCode(200).setBody(
        """{"response":{"key_paired_vins":["$vin"],"unpaired_vins":[],"vehicle_info":{"$vin":{"vehicle_command_protocol_required":true}}}}""",
    )

    private fun vehicleDataJson(shiftState: String?, speed: String?, ft: Int): String {
        val shiftJson = shiftState?.let { "\"$it\"" } ?: "null"
        val speedJson = speed?.let { "\"$it\"" } ?: "null"
        return """
        {
          "response": {
            "id": 1,
            "user_id": 1,
            "vehicle_id": 1,
            "vin": "$vin",
            "access_type": "OWNER",
            "granular_access": {"hide_private": false},
            "tokens": [],
            "state": "online",
            "in_service": false,
            "id_s": "1",
            "calendar_enabled": false,
            "api_version": 80,
            "ble_autopair_enrolled": true,
            "charge_state": {},
            "climate_state": {},
            "drive_state": {
              "shift_state": $shiftJson,
              "speed": $speedJson,
              "timestamp": 1700000000000
            },
            "gui_settings": {},
            "vehicle_config": {},
            "vehicle_state": {
              "ft": $ft,
              "locked": true,
              "is_user_present": false
            }
          }
        }
        """.trimIndent()
    }

    private fun handleSignedCommand(
        request: RecordedRequest,
        onHandshake: () -> Unit,
        onFrunkCommand: () -> Unit,
        faultFor: ((Int) -> MessageFault?)? = null,
    ): MockResponse {
        val json = JSONObject(request.body.readUtf8())
        val raw = Base64.getDecoder().decode(json.getString("routable_message"))
        val msg = UniversalMessage.RoutableMessage.parseFrom(raw)
        val responseBytes = if (msg.hasSessionInfoRequest()) {
            onHandshake()
            buildHandshakeResponse(msg)
        } else {
            val unsigned = Vcsec.UnsignedMessage.parseFrom(msg.protobufMessageAsBytes)
            assertEquals(
                Vcsec.ClosureMoveType_E.CLOSURE_MOVE_TYPE_MOVE,
                unsigned.closureMoveRequest.frontTrunk,
            )
            onFrunkCommand()
            faultFor?.invoke(msg.signatureData.getHMACPersonalizedData().epoch.byteAt(0).toInt())?.let { fault ->
                val reply = UniversalMessage.RoutableMessage.parseFrom(buildHandshakeResponse(msg, epoch = 9))
                    .toBuilder()
                    .setSignedMessageStatus(UniversalMessage.MessageStatus.newBuilder()
                        .setOperationStatus(UniversalMessage.OperationStatus_E.OPERATIONSTATUS_ERROR)
                        .setSignedMessageFault(fault))
                    .build()
                return signedResponse(reply.toByteArray())
            }
            val vcsecResp = Vcsec.FromVCSECMessage.newBuilder()
                .setCommandStatus(
                    Vcsec.CommandStatus.newBuilder()
                        .setOperationStatus(Vcsec.OperationStatus_E.OPERATIONSTATUS_OK),
                )
                .build()
            UniversalMessage.RoutableMessage.newBuilder()
                .setFromDestination(msg.toDestination)
                .setToDestination(msg.fromDestination)
                .setRequestUuid(msg.uuid)
                .setProtobufMessageAsBytes(vcsecResp.toByteString())
                .build()
                .toByteArray()
        }
        return signedResponse(responseBytes)
    }

    private fun signedResponse(responseBytes: ByteArray): MockResponse {
        val b64 = Base64.getEncoder().encodeToString(responseBytes)
        return MockResponse().setResponseCode(200).setBody("""{"response":"$b64"}""")
    }

    private fun buildHandshakeResponse(hello: UniversalMessage.RoutableMessage, epoch: Byte = 7): ByteArray {
        val sharedX = KeyAgreement.getInstance("ECDH").run {
            init(vehicleKeyPair.private)
            doPhase(appKeyPair.public, true)
            generateSecret()
        }
        val sessionKey = MessageDigest.getInstance("SHA-1").digest(sharedX).copyOf(16)
        val sessionInfoKey = hmac(sessionKey, "session info".toByteArray(Charsets.US_ASCII))
        val infoBytes = Signatures.SessionInfo.newBuilder()
            .setCounter(1)
            .setClockTime(100)
            .setPublicKey(ByteString.copyFrom(uncompressedSec1(vehicleKeyPair.public as ECPublicKey)))
            .setEpoch(ByteString.copyFrom(ByteArray(16) { epoch }))
            .setStatus(Signatures.Session_Info_Status.SESSION_INFO_STATUS_OK)
            .build()
            .toByteArray()
        val metadata = ByteArrayOutputStream().run {
            for ((tag, bytes) in listOf(
                0 to byteArrayOf(Signatures.SignatureType.SIGNATURE_TYPE_HMAC.number.toByte()),
                2 to vin.toByteArray(Charsets.US_ASCII),
                6 to hello.uuid.toByteArray(),
            )) {
                write(tag); write(bytes.size); write(bytes)
            }
            write(0xff)
            toByteArray()
        }
        val tag = hmac(sessionInfoKey, metadata + infoBytes)
        return UniversalMessage.RoutableMessage.newBuilder()
            .setFromDestination(hello.toDestination)
            .setToDestination(hello.fromDestination)
            .setRequestUuid(hello.uuid)
            .setSessionInfo(ByteString.copyFrom(infoBytes))
            .setSignatureData(
                Signatures.SignatureData.newBuilder()
                    .setSessionInfoTag(Signatures.HMAC_Signature_Data.newBuilder().setTag(ByteString.copyFrom(tag))),
            )
            .build()
            .toByteArray()
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(data)
    }

    private fun generateFull32ByteP256Pair(): KeyPair {
        repeat(16) {
            val pair = KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()
            if (FleetVirtualKeyStore.hasFull32ByteCoordinates(pair.public as ECPublicKey)) return pair
        }
        error("Failed to generate 32-byte coordinate EC P-256 key")
    }

    private fun uncompressedSec1(publicKey: ECPublicKey): ByteArray {
        fun pad32(value: BigInteger): ByteArray {
            val raw = value.toByteArray()
            val out = ByteArray(32)
            val srcOffset = if (raw.size > 32) raw.size - 32 else 0
            val dstOffset = if (raw.size < 32) 32 - raw.size else 0
            System.arraycopy(raw, srcOffset, out, dstOffset, minOf(32, raw.size))
            return out
        }
        return byteArrayOf(0x04) + pad32(publicKey.w.affineX) + pad32(publicKey.w.affineY)
    }
}
