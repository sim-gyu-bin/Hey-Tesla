package com.heytesla.app.e2e

import com.heytesla.app.peer.OfficialTeslaPeer
import com.heytesla.app.peer.OfficialTeslaPeer.RequestKind
import com.heytesla.app.speech.KoreanSpeechCleanup
import com.heytesla.app.speech.KoreanSpeechFailure
import com.heytesla.app.speech.KoreanSpeechStreamResult
import com.heytesla.app.speech.SpeechCommandParser
import com.heytesla.app.speech.SpeechCommandPhrases
import com.heytesla.app.speech.product.OpenAiKey
import com.heytesla.app.speech.product.ProductTranscription
import com.heytesla.app.speech.product.ProductUtteranceBuffer
import com.heytesla.app.speech.product.ProductVad
import com.heytesla.app.speech.product.ProductVoiceGuardReason as Guard
import com.heytesla.app.speech.product.ProductVoiceSession
import com.heytesla.app.speech.product.VoiceEngine
import com.heytesla.app.speech.product.VoiceFallback
import com.heytesla.app.vehicle.connection.VehiclePeerHarness
import com.heytesla.app.vehicle.frunk.TeslaFrunkPolicy
import com.heytesla.app.vehicle.key.TeslaKeyStage
import com.heytesla.app.vehicle.protocol.TeslaGear
import com.tesla.generated.universalmessage.UniversalMessage
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Android 마이크/Controller/JNI/RF 제외. 파일 입력에서 생산 PCM·전사·세션·차량 코어까지 실행한다. */
class TeslaVoiceLiveE2ETest {
    @Test(timeout = 45_000) fun waitAndClean() = fixture("WAIT_CLEAN", "frunk_clean", true, wait = true)
    @Test(timeout = 45_000) fun internalGap() = fixture("INTERNAL_GAP", "frunk_internal_gap", true,
        guards = setOf(Guard.INTERNAL_GAP))
    @Test(timeout = 45_000) fun trailingNoise() = fixture("TRAILING_NOISE", "frunk_trailing_noise", true,
        guards = tail)
    @Test(timeout = 45_000) fun trailingCancel() = fixture("TRAILING_CANCEL", "frunk_trailing_cancel", false,
        guards = tail, cancelSuffix = true)
    @Test(timeout = 45_000) fun negativeTrunk() = fixture("NEGATIVE_TRUNK", "negative_trunk", false)
    @Test(timeout = 45_000) fun negativeDontOpen() = fixture("NEGATIVE_DONT_OPEN", "negative_dont_open", false)
    @Test(timeout = 45_000) fun offlineGuardNoLocalDecode() = fixture("OFFLINE_GUARD", "frunk_internal_gap", false,
        guards = setOf(Guard.INTERNAL_GAP), offline = true)

    @Test fun bundledWavsAreBoundedPcm() {
        for (name in fixtures.keys) check(resource("$name.wav").use(::pcm).size in 32_000..160_000)
    }

    @Test(timeout = 45_000) fun bundledGuardStatesWithRealSilero() {
        assumeTrue("호스트 Silero 미설정", hostVadRequested())
        HostSilero().use { vad ->
            for ((name, expected) in fixtures) {
                val audio = resource("$name.wav").use(::pcm)
                val buffer = ProductUtteranceBuffer(vad)
                try {
                    for (offset in audio.indices step ProductUtteranceBuffer.CHUNK_BYTES) {
                        val count = minOf(ProductUtteranceBuffer.CHUNK_BYTES, audio.size - offset)
                        if (buffer.append(audio, count, (offset + count) / 32L, offset) ==
                            ProductUtteranceBuffer.Status.OBSERVED) break
                    }
                    check(buffer.status == ProductUtteranceBuffer.Status.OBSERVED) { name }
                    val verified = buffer.verify()
                    check(buffer.guardReason in expected && verified == (buffer.guardReason == null)) { name }
                    println("VOICE_FIXTURE $name guard=${buffer.guardReason?.name ?: "NONE"} PASS")
                } finally {
                    buffer.clear()
                    audio.fill(0)
                }
            }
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
                run(id, { file.inputStream().use(::pcm) }, key, positive, null, false, false)
            } catch (_: AssertionError) {
                failures++ // 모든 동의된 파일을 검증하되 이름·전사는 노출하지 않는다.
            }
        }
        check(failures == 0) { "EXTRA_WAV_FAILURES=$failures" }
    }

    private fun fixture(id: String, name: String, positive: Boolean, guards: Set<Guard?> = setOf(null),
        wait: Boolean = false, cancelSuffix: Boolean = false, offline: Boolean = false) {
        val key = if (offline) {
            assumeTrue("호스트 Silero 미설정", hostVadRequested())
            null
        } else liveKey()
        run(id, { resource("$name.wav").use(::pcm) }, key, positive, guards, wait, cancelSuffix)
    }

    private fun run(id: String, input: () -> ByteArray, key: OpenAiKey?, positive: Boolean,
        guards: Set<Guard?>?, wait: Boolean, cancelSuffix: Boolean) {
        var stage = "PCM"
        var guard: Guard? = null
        var engine: VoiceEngine? = null
        var fallback: VoiceFallback? = null
        var ms: Long? = null
        var action = 0
        var open = false
        var pass = false
        try {
            val audio = input()
            try {
                stage = "VEHICLE"
                VehiclePeerHarness(OfficialTeslaPeer(autoHandshake = !wait, allowFrunk = true)).use { h ->
                    if (wait) startWithWait(h) else h.startDrive()
                    h.replyDrive()
                    check(h.parkStates.last().first?.gear == TeslaGear.P && h.parkStates.last().second == null)
                    val voice = ProductVoiceSession()
                    h.stoppingObserver = voice::stop
                    check(voice.start() && voice.beginPreparation())
                    stage = "SILERO"
                    HostSilero().use { vad ->
                        voice.preparationFinished(true, false, null)
                        check(voice.beginCapture())
                        val buffer = ProductUtteranceBuffer(vad)
                        // 오프라인은 키가 있어도 연결이 검증되지 않은 경로를 재현한다.
                        val turn = ProductTranscription(SpeechCommandPhrases, { key ?: OfflineSentinel.key },
                            { key != null }, ::millis, { voice.stopReason.get() != null }, onEarlyFailure = {})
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
                                voice.captureFinished(released = true, clean = true) // 파일 입력에는 Android 마이크가 없다.
                                stage = "REVIEW"
                                val decodeStart = millis()
                                val review = turn.review(buffer, vad)
                                guard = buffer.guardReason
                                val result = when (review) {
                                    ProductTranscription.Review.Verified -> {
                                        check(voice.beginRecognition())
                                        turn.decode(buffer, vad) { _, _ ->
                                            local++ // 폴백 진입 관찰. 호스트에서 Zipformer JNI를 가장하지 않는다.
                                            KoreanSpeechStreamResult(null, KoreanSpeechFailure.DECODE_FAILED,
                                                null, null, 0, false, true, false)
                                        }
                                    }
                                    is ProductTranscription.Review.FullLive -> {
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
                                // 문자열 자체를 단언 메시지에 넣지 않는다. 모의 차량만 연결되어 있다.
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
                        // 실제 호스트 Silero 프로세스 종료를 확인한 뒤에만 음성 lease 정리를 보고한다.
                        vad.close()
                        voice.recognizerClosed(KoreanSpeechCleanup(true, true, 0))
                        val completion = checkNotNull(voice.complete(millis()))
                        stage = "ACTION"
                        try {
                            completion.gate?.let { gate ->
                                check(gate.takeForDispatch(millis(), completion.microphoneReleased, completion.cleanupConfirmed))
                                check(!gate.takeForDispatch(millis(), true, true))
                                dispatch(h, wait)
                            }
                        } finally {
                            action = h.requests.count { it.kind == RequestKind.FRUNK }
                            open = h.session.frunkPolicy?.openObserved == true
                        }
                        stage = "EXPECTATION"
                        check(guards == null || guard in guards)
                        check(local == 0)
                        if (key == null) {
                            check(engine == null && fallback == VoiceFallback.OFFLINE && rearmed)
                        } else {
                            check(engine == VoiceEngine.OPENAI_LIVE && fallback == null && finalTranscript)
                        }
                        if (positive) check(decision == ProductVoiceSession.Decision.ACCEPTED && action == 1 && open)
                        else {
                            check(action == 0 && !open)
                            if (key != null) check(decision == ProductVoiceSession.Decision.WAIT ||
                                (decision == ProductVoiceSession.Decision.STOP && voice.stopReason.get() == "FRUNK_VOICE_CANCELED"))
                        }
                        pass = true
                    }
                }
            } finally { audio.fill(0) }
        } catch (_: Exception) {
            // JSON/HTTP/파일 예외나 전사 원문을 Gradle 로그·XML로 넘기지 않는다.
            throw AssertionError("VOICE_E2E $id failed at $stage")
        } finally {
            println("VOICE_E2E $id engine=${engine?.name ?: "NONE"} guard=${guard?.name ?: "NONE"} " +
                "fallback=${fallback?.name ?: "NONE"} ms=${ms ?: -1} action=$action body=$open " +
                "${if (pass) "PASS" else "FAIL"} stage=$stage")
        }
    }

    private fun startWithWait(h: VehiclePeerHarness) {
        h.start()
        val deadline = h.session.stageDeadline
        val info = h.peer.sessionInfoResponse(h.handshakes.single().contextId, h.clock.elapsed)
        val message = UniversalMessage.RoutableMessage.parseFrom(info.copyOfRange(2, info.size)).toBuilder()
            .clearSessionInfo().clearSignatureData()
            .setSignedMessageStatus(UniversalMessage.MessageStatus.newBuilder()
                .setOperationStatus(UniversalMessage.OperationStatus_E.OPERATIONSTATUS_WAIT)).build()
        h.inject(OfficialTeslaPeer.frame(message.toByteArray())); h.settle()
        check(!h.session.sealed && h.session.stageDeadline == deadline && h.requests.isEmpty())
        check(h.observations.last().disposition == "RESPONSE_WAITING")
        h.inject(info); h.settle()
        h.finishBodyPreflight()
    }

    private fun dispatch(h: VehiclePeerHarness, manualHello: Boolean) {
        check(h.command()); h.settle()
        if (manualHello) h.answerHandshake()
        h.replyDrive()
        if (manualHello) h.answerHandshake()
        check(h.requests.last().kind == RequestKind.FRUNK)
        h.inject(h.peer.encryptedResponse(h.requests.last().id, byteArrayOf())); h.settle()
        check(h.session.frunkPolicy?.commandAcknowledged == true && h.session.frunkPolicy?.openObserved == false)
        if (manualHello) h.answerHandshake()
        check(h.requests.last().kind == RequestKind.BODY)
        h.replyBody()
        check(h.stopStage == TeslaKeyStage.COMPLETE)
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

    private companion object {
        val EXTRA = Regex("(?:positive|negative)_.+\\.wav")
        val tail = setOf(Guard.TRAILING_RELATIVE_LEVEL, Guard.TRAILING_ABSOLUTE_LEVEL)
        val fixtures: Map<String, Set<Guard?>> = mapOf(
            "frunk_clean" to setOf(null),
            "frunk_internal_gap" to setOf(Guard.INTERNAL_GAP),
            "frunk_trailing_noise" to tail,
            "frunk_trailing_cancel" to tail,
            "negative_trunk" to setOf(null),
            "negative_dont_open" to setOf(null),
        )
        fun hostVadRequested() = !System.getenv("HEY_TESLA_E2E_PYTHON").isNullOrBlank() || keyFile()?.isFile == true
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
        private val worker = ProcessBuilder(System.getenv("HEY_TESLA_E2E_PYTHON") ?: "python3", "-B", "-u", "-c",
            resource("silero_bridge.py").bufferedReader().use { it.readText() },
            File("../.local-models/sherpa-assets/silero-vad/silero_vad.int8.onnx").absolutePath)
            .redirectError(File("/dev/null")).apply {
                environment().remove("HEY_TESLA_LIVE_KEY_FILE")
                environment().remove("HEY_TESLA_E2E_EXTRA_WAV_DIR")
            }.start()
        private val send = DataOutputStream(BufferedOutputStream(worker.outputStream))
        private val receive = BufferedInputStream(worker.inputStream)
        private var closed = false
        private val deadline = millis() + 35_000L

        init {
            try { check(response(5_000) == 'K'.code) }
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
