package com.heytesla.app.e2e

import com.boltfortesla.teslafleetsdk.TeslaFleetApi
import com.google.protobuf.ByteString
import com.heytesla.app.fleet.FleetCommandResult
import com.heytesla.app.fleet.FleetConfig
import com.heytesla.app.fleet.FleetFrunkController
import com.heytesla.app.fleet.FleetOAuthClient
import com.heytesla.app.fleet.FleetSessionCacheStore
import com.heytesla.app.fleet.FleetTokenStore
import com.heytesla.app.fleet.FleetTokens
import com.heytesla.app.fleet.FleetVirtualKeyStore
import com.heytesla.app.fleet.VehicleCommandIntent
import com.heytesla.app.speech.KoreanSpeechCleanup
import com.heytesla.app.speech.KoreanSpeechFailure
import com.heytesla.app.speech.KoreanSpeechStreamResult
import com.heytesla.app.speech.SpeechCommandParser
import com.heytesla.app.speech.SpeechCommandPhrases
import com.heytesla.app.speech.product.OpenAiKey
import com.heytesla.app.speech.product.ProductSpeechGuard
import com.heytesla.app.speech.product.ProductTranscription
import com.heytesla.app.speech.product.ProductUtteranceBuffer
import com.heytesla.app.speech.product.ProductVad
import com.heytesla.app.speech.product.ProductVoiceGuardReason as Guard
import com.heytesla.app.speech.product.ProductVoiceSession
import com.heytesla.app.speech.product.VoiceEngine
import com.heytesla.app.speech.product.VoiceFallback
import com.tesla.generated.signatures.Signatures
import com.tesla.generated.universalmessage.UniversalMessage
import com.tesla.generated.vcsec.Vcsec
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.math.BigInteger
import java.nio.file.Files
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
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem

/** Android 마이크/Controller/JNI 제외. 파일 입력에서 생산 PCM·전사·세션·Fleet SDK 서명 프렁크까지 실행한다. */
class TeslaVoiceLiveE2ETest {
    @Test(timeout = 45_000) fun cleanFrunk() = fixture("CLEAN_FRUNK", "frunk_clean", true)
    @Test(timeout = 45_000) fun internalGap() = fixture("INTERNAL_GAP", "frunk_internal_gap", true,
        guards = setOf(Guard.INTERNAL_GAP))
    @Test(timeout = 45_000) fun trailingNoise() = fixture("TRAILING_NOISE", "frunk_trailing_noise", true,
        guards = setOf(Guard.TRAILING_RELATIVE_LEVEL))
    @Test(timeout = 45_000) fun trailingCancel() = fixture("TRAILING_CANCEL", "frunk_trailing_cancel", false,
        guards = setOf(Guard.INTERNAL_GAP), cancelSuffix = true)
    @Test(timeout = 45_000) fun negativeTrunk() = fixture("NEGATIVE_TRUNK", "negative_trunk", false)
    @Test(timeout = 45_000) fun negativeDontOpen() = fixture("NEGATIVE_DONT_OPEN", "negative_dont_open", false)
    @Test(timeout = 45_000) fun offlineGuardNoLocalDecode() = fixture("OFFLINE_GUARD", "frunk_trailing_cancel", false,
        guards = setOf(Guard.INTERNAL_GAP), offline = true)

    @Test fun bundledWavsAreBoundedPcm() {
        for (name in fixtures.keys) check(resource("$name.wav").use(::pcm).size in 32_000..160_000)
    }

    private fun checkGuard(vad: ProductVad, name: String, audio: ByteArray, expected: Set<Guard?>) {
        val buffer = ProductUtteranceBuffer(vad)
        try {
            for (offset in audio.indices step ProductUtteranceBuffer.CHUNK_BYTES) {
                val count = minOf(ProductUtteranceBuffer.CHUNK_BYTES, audio.size - offset)
                if (buffer.append(audio, count, (offset + count) / 32L, offset) ==
                    ProductUtteranceBuffer.Status.OBSERVED
                ) break
            }
            check(buffer.status == ProductUtteranceBuffer.Status.OBSERVED) { "$name ${buffer.status}" }
            val verified = buffer.verify()
            check(buffer.guardReason in expected && verified == (buffer.guardReason == null)) {
                "$name guard=${buffer.guardReason} verified=$verified"
            }
            if (!verified) check(buffer.pcm == null && !buffer.verifiedBy(vad))
            println("VOICE_FIXTURE $name guard=${buffer.guardReason?.name ?: "NONE"} PASS")
        } finally {
            buffer.clear()
            audio.fill(0)
        }
    }

    @Test(timeout = 45_000) fun bundledGuardStatesWithRealSilero() {
        assumeTrue("호스트 Silero 미설정", hostVadRequested())
        HostSilero().use { vad ->
            for ((name, expected) in fixtures) {
                checkGuard(vad, name, resource("$name.wav").use(::pcm), expected)
            }
        }
    }

    @Test(timeout = 45_000) fun noiseAndCancellationAfterPrimaryEndpointStillBlockLocalDecode() {
        assumeTrue("호스트 Silero 미설정", hostVadRequested())
        HostSilero().use { vad ->
            for (name in listOf("frunk_trailing_noise", "frunk_trailing_cancel")) {
                // 원본과 다른 시점에 후행 소리가 시작되는 경우를 확인한다.
                // 두 소리 사이의 무음만 늘려 endpoint 직후의 차단도 독립 검증한다.
                val audio = resource("$name.wav").use(::pcm)
                val split = 1_500 * 32
                val pause = 160 * 32
                val delayed = ByteArray(audio.size + pause)
                audio.copyInto(delayed, endIndex = split)
                audio.copyInto(delayed, destinationOffset = split + pause, startIndex = split)
                audio.fill(0)
                checkGuard(vad, "${name}_delayed", delayed, tail)
            }
        }
    }

    @Test(timeout = 45_000) fun realSileroDistinguishesWeakNoiseFromStrongCutoffOnGuardedWav() {
        assumeTrue("호스트 Silero 미설정", hostVadRequested())
        HostSilero().use { vad ->
            val audio = resource("frunk_internal_gap.wav").use(::pcm)
            for (level in listOf(400, 700, 1000)) {
                val buffer = ProductUtteranceBuffer(vad)
                try {
                    for (offset in audio.indices step ProductUtteranceBuffer.CHUNK_BYTES) {
                        val count = minOf(ProductUtteranceBuffer.CHUNK_BYTES, audio.size - offset)
                        if (buffer.append(audio, count, (offset + count) / 32L, offset) ==
                            ProductUtteranceBuffer.Status.OBSERVED
                        ) break
                    }
                    val pcm = checkNotNull(buffer.pcm)
                    val end = ProductSpeechGuard(pcm, buffer.bytes).requiredBytes
                    val noise = kotlin.random.Random(17)
                    for (i in end - 60 * 32 until end step 2) {
                        val sample = if (noise.nextBoolean()) level else -level
                        pcm[i] = sample.toByte()
                        pcm[i + 1] = (sample shr 8).toByte()
                    }
                    var safe: Boolean? = null
                    check(!kotlinx.coroutines.runBlocking { buffer.verifyForLive(vad) { safe = it } })
                    check(buffer.guardReason == Guard.INTERNAL_GAP && safe == (level < 1000)) { "RMS=$level" }
                    check(pcm.all { it == 0.toByte() })
                } finally {
                    buffer.clear()
                }
            }
            audio.fill(0)
        }
    }

    @Test fun extraWavs() {
        val dir = System.getenv("HEY_TESLA_E2E_EXTRA_WAV_DIR")?.takeIf(String::isNotBlank)?.let(::File)
        assumeTrue("추가 WAV 디렉터리 미지정", dir != null)
        val key = liveKey()
        val wavs = checkNotNull(dir?.listFiles()) { "EXTRA_DIR_UNREADABLE" }.filter {
            it.isFile && EXTRA.matches(it.name)
        }.sortedBy { it.name }
        check(wavs.isNotEmpty()) { "EXTRA_WAV_EMPTY" }
        var failures = 0
        for ((index, file) in wavs.withIndex()) {
            val positive = file.name.startsWith("positive_")
            val id = "EXTRA_${if (positive) "POSITIVE" else "NEGATIVE"}_${index + 1}"
            try {
                run(id, { file.inputStream().use(::pcm) }, key, positive, null, false)
            } catch (_: AssertionError) {
                failures++
            }
        }
        check(failures == 0) { "EXTRA_WAV_FAILURES=$failures" }
    }

    private fun fixture(
        id: String,
        name: String,
        positive: Boolean,
        guards: Set<Guard?> = setOf(null),
        cancelSuffix: Boolean = false,
        offline: Boolean = false,
    ) {
        val key = if (offline) {
            assumeTrue("호스트 Silero 미설정", hostVadRequested())
            null
        } else liveKey()
        run(id, { resource("$name.wav").use(::pcm) }, key, positive, guards, cancelSuffix)
    }

    private fun run(
        id: String,
        input: () -> ByteArray,
        key: OpenAiKey?,
        positive: Boolean,
        guards: Set<Guard?>?,
        cancelSuffix: Boolean,
    ) {
        var stage = "PCM"
        var guard: Guard? = null
        var engine: VoiceEngine? = null
        var fallback: VoiceFallback? = null
        var ms: Long? = null
        var action = 0
        var acknowledged = false
        var pass = false
        val harness = MockFleetHarness()
        try {
            val audio = input()
            try {
                stage = "VOICE"
                val voice = ProductVoiceSession()
                check(voice.start() && voice.beginPreparation())
                stage = "SILERO"
                HostSilero().use { vad ->
                    voice.preparationFinished(true, false, null)
                    check(voice.beginCapture())
                    val buffer = ProductUtteranceBuffer(vad)
                    val turn = ProductTranscription(
                        SpeechCommandPhrases,
                        { key ?: OfflineSentinel.key },
                        { key != null },
                        ::millis,
                        { voice.stopReason.get() != null },
                        onEarlyFailure = {},
                    )
                    var local = 0
                    var decision: ProductVoiceSession.Decision? = null
                    var finalTranscript = false
                    var rearmed = false
                    try {
                        runBlocking {
                            stage = "CAPTURE"
                            check(turn.beforeStart(this) { true })
                            val started = millis()
                            var offset = 0
                            while (offset < audio.size) {
                                val count = minOf(640, audio.size - offset)
                                val due = started + (offset + count) / 32
                                delay((due - millis()).coerceAtLeast(0))
                                val status = buffer.append(audio, count, millis(), offset)
                                offset += count
                                turn.append(buffer)
                                if (status == ProductUtteranceBuffer.Status.OBSERVED) break
                                check(status == ProductUtteranceBuffer.Status.CAPTURING ||
                                    status == ProductUtteranceBuffer.Status.WAITING)
                            }
                            check(buffer.status == ProductUtteranceBuffer.Status.OBSERVED)
                            voice.captureFinished(released = true, clean = true)
                            stage = "REVIEW"
                            val decodeStart = millis()
                            val review = turn.review(buffer, vad) { _, _ ->
                                local++
                                error("독립 후행 발화는 로컬 인식 금지")
                            }
                            guard = buffer.guardReason
                            val result = when (review) {
                                ProductTranscription.Review.Verified -> {
                                    check(voice.beginRecognition())
                                    turn.decode(buffer, vad) { _, _ ->
                                        local++
                                        KoreanSpeechStreamResult(
                                            null, KoreanSpeechFailure.DECODE_FAILED,
                                            null, null, 0, false, true, false,
                                        )
                                    }
                                }
                                is ProductTranscription.Review.FullAudio -> {
                                    check(buffer.pcm == null && !buffer.verifiedBy(vad) && voice.beginRecognition())
                                    review.result
                                }
                                ProductTranscription.Review.Rejected -> {
                                    check(buffer.pcm == null)
                                    rearmed = voice.retryGuardRejected(buffer.status, guard, null)
                                    null
                                }
                                ProductTranscription.Review.Canceled -> {
                                    voice.stop("FRUNK_VOICE_CANCELED")
                                    null
                                }
                            }
                            ms = millis() - decodeStart
                            val onset = checkNotNull(buffer.startedAt)
                            decision = result?.let { voice.acceptRecognition(it, buffer.bytes, onset, millis()) }
                            finalTranscript = result?.let {
                                it.failure == null && it.decodeCompleted && it.consumedBytes == buffer.bytes &&
                                    it.text?.let(SpeechCommandParser::normalize)?.isNotEmpty() == true
                            } == true
                            stage = "GRAMMAR"
                            if (cancelSuffix && decision != ProductVoiceSession.Decision.ACCEPTED) {
                                check(result?.text?.let(SpeechCommandParser::normalize)?.endsWith("아니") == true)
                            }
                        }
                    } finally {
                        engine = turn.engine
                        fallback = turn.fallback
                        buffer.clear()
                        runBlocking { turn.close() }
                    }
                    vad.close()
                    voice.recognizerClosed(KoreanSpeechCleanup(true, true, 0))
                    val completion = checkNotNull(voice.complete(millis()))
                    stage = "FLEET_ACTION"
                    completion.gate?.let { gate ->
                        check(gate.takeForDispatch(millis(), completion.microphoneReleased, completion.cleanupConfirmed))
                        check(!gate.takeForDispatch(millis(), true, true))
                        val res = runBlocking { harness.executeFrunkOpen() }
                        acknowledged = res is FleetCommandResult.Acknowledged
                    }
                    action = harness.frunkCount
                    stage = "EXPECTATION"
                    check(guards == null || guard in guards)
                    check(local == 0)
                    if (key == null) {
                        check(engine == null && fallback == VoiceFallback.OFFLINE && rearmed)
                    } else {
                        check(engine == VoiceEngine.OPENAI_LIVE && fallback == null && finalTranscript)
                    }
                    if (positive) check(decision == ProductVoiceSession.Decision.ACCEPTED && action == 1 && acknowledged)
                    else {
                        check(action == 0 && !acknowledged)
                        if (key != null) check(decision == ProductVoiceSession.Decision.WAIT ||
                            (decision == ProductVoiceSession.Decision.STOP && voice.stopReason.get() == "FRUNK_VOICE_CANCELED"))
                    }
                    pass = true
                }
            } finally {
                audio.fill(0)
            }
        } catch (_: Exception) {
            throw AssertionError("VOICE_E2E $id failed at $stage")
        } finally {
            harness.close()
            println(
                "VOICE_E2E $id engine=${engine?.name ?: "NONE"} guard=${guard?.name ?: "NONE"} " +
                    "fallback=${fallback?.name ?: "NONE"} ms=${ms ?: -1} action=$action ack=$acknowledged " +
                    "${if (pass) "PASS" else "FAIL"} stage=$stage",
            )
        }
    }

    private fun liveKey(): OpenAiKey {
        val file = keyFile()
        assumeTrue("Live 키 파일 미지정 또는 없음", file?.isFile == true)
        return try {
            checkNotNull(file).inputStream().use {
                val data = it.readNBytes(514)
                try {
                    check(data.size < 514)
                    checkNotNull(OpenAiKey.parse(data.toString(Charsets.US_ASCII).trim()))
                } finally { data.fill(0) }
            }
        } catch (_: Exception) { throw AssertionError("LIVE_KEY_UNREADABLE_OR_INVALID") }
    }

    private object OfflineSentinel {
        val key = checkNotNull(OpenAiKey.parse("sk-" + "z".repeat(32)))
    }

    private class MockFleetHarness : AutoCloseable {
        private val vin = "5YJ3E1EA7KF000000"
        private val dir = Files.createTempDirectory("fleet-e2e-").toFile()
        private val server = MockWebServer()
        private val appPair = generateP256()
        private val vehiclePair = generateP256()
        var frunkCount = 0
            private set
        private val config = FleetConfig("client-id-12345678", "client-secret-12345678", "owner.example.com", region = TeslaFleetApi.Region.NA_APAC)
        private val controller: FleetFrunkController

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.contains("/vehicle_data") -> MockResponse().setResponseCode(200).setBody(
                            """{"response":{"id":1,"user_id":1,"vehicle_id":1,"vin":"$vin","access_type":"OWNER","granular_access":{"hide_private":false},"tokens":[],"state":"online","in_service":false,"id_s":"1","calendar_enabled":false,"api_version":80,"ble_autopair_enrolled":true,"charge_state":{},"climate_state":{},"drive_state":{"shift_state":"P","speed":null,"timestamp":1700000000000},"gui_settings":{},"vehicle_config":{},"vehicle_state":{"ft":0,"locked":true,"is_user_present":false}}}""",
                        )
                        path.endsWith("/fleet_status") -> MockResponse().setResponseCode(200).setBody(
                            """{"response":{"key_paired_vins":["$vin"],"unpaired_vins":[],"vehicle_info":{"$vin":{"vehicle_command_protocol_required":true}}}}""",
                        )
                        path.endsWith("/signed_command") -> handleSigned(request)
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()
            val aes1 = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val aes2 = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val tokenStore = FleetTokenStore(dir, { aes1 }, {})
            val sessionStore = FleetSessionCacheStore(dir, { aes2 }, {})
            tokenStore.save(FleetTokens("acc-token", "ref-token", System.currentTimeMillis() + 3_600_000L))
            val http = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
            val oauth = FleetOAuthClient(
                tokenStore = tokenStore,
                httpClient = http,
                tokenUrlOverride = server.url("/oauth2/v3/token").toString(),
                fleetBaseUrlOverride = server.url("").toString().trimEnd('/'),
            )
            controller = FleetFrunkController(
                virtualKeyStore = FleetVirtualKeyStore(appPair),
                oauthClient = oauth,
                sessionCacheStore = sessionStore,
                isNetworkValidated = { true },
                nowMs = ::millis,
                sharedHttpClient = http,
                baseUrlInterceptor = Interceptor { chain ->
                    val orig = chain.request()
                    val url = server.url(orig.url.encodedPath + (orig.url.encodedQuery?.let { "?$it" } ?: ""))
                    chain.proceed(orig.newBuilder().url(url).build())
                },
            )
        }

        suspend fun executeFrunkOpen(): FleetCommandResult =
            controller.executeCommand(VehicleCommandIntent.FRUNK_OPEN, config, vin)

        private fun handleSigned(request: RecordedRequest): MockResponse {
            val raw = Base64.getDecoder().decode(JSONObject(request.body.readUtf8()).getString("routable_message"))
            val msg = UniversalMessage.RoutableMessage.parseFrom(raw)
            val bytes = if (msg.hasSessionInfoRequest()) {
                val sharedX = KeyAgreement.getInstance("ECDH").run {
                    init(vehiclePair.private); doPhase(appPair.public, true); generateSecret()
                }
                val sessionKey = MessageDigest.getInstance("SHA-1").digest(sharedX).copyOf(16)
                val infoKey = Mac.getInstance("HmacSHA256").run {
                    init(SecretKeySpec(sessionKey, "HmacSHA256"))
                    doFinal("session info".toByteArray(Charsets.US_ASCII))
                }
                val info = Signatures.SessionInfo.newBuilder().setCounter(1).setClockTime(100)
                    .setPublicKey(ByteString.copyFrom(uncompressedSec1(vehiclePair.public as ECPublicKey)))
                    .setEpoch(ByteString.copyFrom(ByteArray(16) { 5 }))
                    .setStatus(Signatures.Session_Info_Status.SESSION_INFO_STATUS_OK).build().toByteArray()
                val meta = ByteArrayOutputStream().run {
                    write(0); write(1); write(Signatures.SignatureType.SIGNATURE_TYPE_HMAC.number)
                    val v = vin.toByteArray(Charsets.US_ASCII); write(2); write(v.size); write(v)
                    val u = msg.uuid.toByteArray(); write(6); write(u.size); write(u)
                    write(0xff); toByteArray()
                }
                val tag = Mac.getInstance("HmacSHA256").run {
                    init(SecretKeySpec(infoKey, "HmacSHA256")); doFinal(meta + info)
                }
                UniversalMessage.RoutableMessage.newBuilder()
                    .setFromDestination(msg.toDestination).setToDestination(msg.fromDestination)
                    .setRequestUuid(msg.uuid).setSessionInfo(ByteString.copyFrom(info))
                    .setSignatureData(Signatures.SignatureData.newBuilder().setSessionInfoTag(
                        Signatures.HMAC_Signature_Data.newBuilder().setTag(ByteString.copyFrom(tag)),
                    )).build().toByteArray()
            } else {
                frunkCount++
                val vcsec = Vcsec.FromVCSECMessage.newBuilder().setCommandStatus(
                    Vcsec.CommandStatus.newBuilder().setOperationStatus(Vcsec.OperationStatus_E.OPERATIONSTATUS_OK),
                ).build()
                UniversalMessage.RoutableMessage.newBuilder()
                    .setFromDestination(msg.toDestination).setToDestination(msg.fromDestination)
                    .setRequestUuid(msg.uuid).setProtobufMessageAsBytes(vcsec.toByteString()).build().toByteArray()
            }
            return MockResponse().setResponseCode(200)
                .setBody("""{"response":"${Base64.getEncoder().encodeToString(bytes)}"}""")
        }

        private fun generateP256(): KeyPair {
            repeat(16) {
                val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
                if (FleetVirtualKeyStore.hasFull32ByteCoordinates(kp.public as ECPublicKey)) return kp
            }
            error("P256")
        }

        private fun uncompressedSec1(pub: ECPublicKey): ByteArray {
            fun pad32(v: BigInteger): ByteArray {
                val r = v.toByteArray(); val o = ByteArray(32)
                val so = if (r.size > 32) r.size - 32 else 0; val doff = if (r.size < 32) 32 - r.size else 0
                System.arraycopy(r, so, o, doff, minOf(32, r.size)); return o
            }
            return byteArrayOf(0x04) + pad32(pub.w.affineX) + pad32(pub.w.affineY)
        }

        override fun close() {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    private companion object {
        val EXTRA = Regex("(?:positive|negative)_.+\\.wav")
        val tail = setOf(Guard.TRAILING_RELATIVE_LEVEL, Guard.TRAILING_ABSOLUTE_LEVEL)
        val fixtures: Map<String, Set<Guard?>> = mapOf(
            "frunk_clean" to setOf(null),
            "frunk_internal_gap" to setOf(Guard.INTERNAL_GAP),
            "frunk_trailing_noise" to setOf(Guard.TRAILING_RELATIVE_LEVEL),
            "frunk_trailing_cancel" to setOf(Guard.INTERNAL_GAP),
            "negative_trunk" to setOf(null),
            "negative_dont_open" to setOf(null),
        )
        fun hostVadRequested() = java.lang.Boolean.getBoolean("heytesla.realSileroHostTest") ||
            !System.getenv("HEY_TESLA_E2E_PYTHON").isNullOrBlank() || keyFile()?.isFile == true
        fun millis() = System.nanoTime() / 1_000_000L
        fun keyFile() = System.getenv("HEY_TESLA_LIVE_KEY_FILE")?.takeIf(String::isNotBlank)?.let(::File)
        fun resource(name: String): InputStream = checkNotNull(TeslaVoiceLiveE2ETest::class.java
            .getResourceAsStream("/e2e-audio/$name"))
        fun pcm(input: InputStream): ByteArray = AudioSystem.getAudioInputStream(BufferedInputStream(input)).use { wav ->
            val f = wav.format
            check(f.encoding == AudioFormat.Encoding.PCM_SIGNED && f.sampleRate == 16_000f &&
                f.channels == 1 && f.sampleSizeInBits == 16 && !f.isBigEndian)
            val max = 15 * 32_000
            check(wav.frameLength in 1..(max / 2).toLong())
            wav.readNBytes(wav.frameLength.toInt() * 2).also { check(it.size == wav.frameLength.toInt() * 2) }
        }
    }

    private class HostSilero : ProductVad, AutoCloseable {
        private val worker = ProcessBuilder(
            System.getenv("HEY_TESLA_E2E_PYTHON") ?: "python3", "-B", "-u", "-c",
            resource("silero_bridge.py").bufferedReader().use { it.readText() },
            File("../.local-models/sherpa-assets/silero-vad/silero_vad.int8.onnx").absolutePath,
        ).redirectError(File("/dev/null")).apply {
            environment().remove("HEY_TESLA_LIVE_KEY_FILE")
            environment().remove("HEY_TESLA_E2E_EXTRA_WAV_DIR")
        }.start()
        private val send = DataOutputStream(BufferedOutputStream(worker.outputStream))
        private val receive = BufferedInputStream(worker.inputStream)
        private var closed = false
        private val deadline = millis() + 35_000L

        init {
            try { check(response(15_000) == 'K'.code) }
            catch (e: Exception) { close(); throw e }
        }

        override fun reset() { check(exchange('R') == 'K'.code) }
        override fun primary(window: FloatArray) = when (exchange('P', window)) {
            'S'.code -> ProductVad.State.SPEECH
            'E'.code -> ProductVad.State.END
            'Q'.code -> ProductVad.State.QUIET
            else -> error("SILERO_PROTOCOL")
        }
        override fun secondary(window: FloatArray) = when (exchange('S', window)) {
            'S'.code -> true
            'E'.code, 'Q'.code -> false
            else -> error("SILERO_PROTOCOL")
        }

        private fun exchange(op: Char, window: FloatArray? = null): Int {
            send.writeByte(op.code)
            window?.forEach(send::writeFloat)
            send.flush()
            return response(2_000)
        }

        private fun response(timeoutMs: Long): Int {
            val until = minOf(millis() + timeoutMs, deadline)
            while (receive.available() == 0) {
                check(worker.isAlive && millis() < until) { "SILERO_RESPONSE_TIMEOUT" }
                Thread.sleep(1)
            }
            return receive.read()
        }

        override fun close() {
            if (closed) return
            closed = true
            try {
                send.close()
                check(worker.waitFor(2, TimeUnit.SECONDS) && worker.exitValue() == 0) { "SILERO_CLOSE" }
            } finally {
                if (worker.isAlive) worker.destroyForcibly()
                receive.close()
            }
        }
    }
}
