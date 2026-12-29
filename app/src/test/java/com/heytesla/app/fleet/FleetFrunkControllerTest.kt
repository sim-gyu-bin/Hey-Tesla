package com.heytesla.app.fleet

import com.boltfortesla.teslafleetsdk.TeslaFleetApi
import com.google.protobuf.ByteString
import com.tesla.generated.signatures.Signatures
import com.tesla.generated.universalmessage.UniversalMessage
import com.tesla.generated.vcsec.Vcsec
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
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
        )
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
            assertEquals(FleetCommandResult.Blocked(expectedReason), res)
        }
        assertEquals(0, signedCalls)

        online = false
        assertEquals(
            FleetCommandResult.Blocked("NETWORK_OFFLINE"),
            newController().executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin),
        )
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
                            MockResponse().setResponseCode(200).setBody(vehicleDataJson(null, null, 0))
                        }
                    }
                    path.endsWith("/wake_up") -> {
                        wakes++
                        MockResponse().setResponseCode(200).setBody("""{"response":{"id":1,"vehicle_id":1,"vin":"$vin","state":"online","access_type":"OWNER","granular_access":{"hide_private":false},"id_s":"1","in_service":false,"calendar_enabled":false}}""")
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
        assertEquals(FleetCommandResult.Blocked("WAKE_COOLDOWN_ACTIVE"), second)
        assertEquals(1, wakes)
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
        assertEquals("RetryConfig(maxRetries=0) must send signed_command exactly once", 1, frunkAttempts)
    }

    private data class Quad(val shift: String?, val speed: String?, val ft: Int, val expected: String)

    private fun vehicleDispatcher(
        shiftState: String?,
        speed: String? = null,
        ft: Int = 0,
        onHandshake: () -> Unit,
        onFrunkCommand: () -> Unit,
    ) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            return when {
                path.contains("/vehicle_data") ->
                    MockResponse().setResponseCode(200).setBody(vehicleDataJson(shiftState, speed, ft))
                path.endsWith("/fleet_status") -> fleetStatusResponse()
                path.endsWith("/signed_command") -> handleSignedCommand(request, onHandshake, onFrunkCommand)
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
        val b64 = Base64.getEncoder().encodeToString(responseBytes)
        return MockResponse().setResponseCode(200).setBody("""{"response":"$b64"}""")
    }

    private fun buildHandshakeResponse(hello: UniversalMessage.RoutableMessage): ByteArray {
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
            .setEpoch(ByteString.copyFrom(ByteArray(16) { 7 }))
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
