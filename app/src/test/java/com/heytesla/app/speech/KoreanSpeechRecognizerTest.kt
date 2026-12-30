package com.heytesla.app.speech

import com.heytesla.app.speech.product.OpenAiKeyStatus
import com.heytesla.app.speech.product.SyntheticLiveSocket
import com.heytesla.app.speech.product.SyntheticVoiceTurn
import com.heytesla.app.speech.product.ProductUtteranceBuffer
import com.heytesla.app.speech.product.ProductVad
import com.heytesla.app.speech.product.ProductVoiceModels
import com.heytesla.app.speech.product.ProductVoiceSession
import com.heytesla.app.speech.product.ProductVoicePreload
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** JNI 자원 경계만 주입하며 실제 prepared owner→제품 정책과 standalone full-close를 검사한다. */
class KoreanSpeechRecognizerTest {
    @Test fun widerSearchKeepsTheAcousticSettingsAndBoostsOnlyTheDefaultCommand() {
        val config = KoreanSpeechRecognizer.config()
        assertEquals("modified_beam_search", config.decodingMethod)
        assertEquals(64, config.maxActivePaths)
        assertEquals(3f, config.hotwordsScore, 0f)
        assertEquals(0f, config.blankPenalty, 0f)
        assertEquals(4, config.modelConfig.numThreads)
        assertEquals(0f, config.featConfig.dither, 0f)
        assertEquals("프렁크 열어줘", SpeechCommandPhrases.sherpaHotwords)
        assertEquals("프렁크열어줘", SpeechCommandPhrases.normalizedSentence)
    }

    @Test fun changingTheWakeWordDerivesANewConsistentSnapshotWithoutChangingProductGrammar() {
        val alternate = SpeechCommandPhrases.copy(displayWakeWord = "안녕 자동차")
        assertEquals("안녕 자동차 프렁크 열어줘", alternate.displaySentence)
        assertEquals("안녕자동차", alternate.normalizedWakeWord)
        assertEquals("안녕자동차프렁크열어줘", alternate.normalizedSentence)
        assertEquals("안녕 자동차/프렁크 열어줘", alternate.sherpaHotwords)
        assertEquals("프렁크 열어줘", SpeechCommandPhrases.displaySentence)
    }

    @Test fun preparedStreamsKeepTheSameCustomBoostAcrossRetries() {
        val phrases = SpeechCommandPhrases.copy(displayWakeWord = "안녕 자동차")
        val backend = NativeBoundary(phrases.displaySentence, expectedHotwords = "안녕 자동차/프렁크 열어줘")
        val owner = requireNotNull(KoreanSpeechRecognizer.prepare(backend, { 0L }, phrases).owner)
        try {
            repeat(2) {
                val result = owner.decode(pcm, pcm.size)
                assertTrue(result.decodeCompleted && result.streamCleanupConfirmed)
                assertEquals(phrases.displaySentence, result.text)
            }
            assertEquals(2, backend.events.count { it == "stream" })
        } finally {
            assertTrue(owner.close().recognizerCleanupConfirmed)
        }
    }

    private val exact = "프렁크 열어줘"
    private val pcm = byteArrayOf(0, 0, 0, -128, -1, 127, -1, -1)

    @Test fun standaloneStillLoadsOnceAndRequiresBothNativeReleases() {
        val backend = NativeBoundary(exact)
        val result = standalone(backend)
        assertEquals(listOf("models", "load", "stream", "accept", "decode", "text",
            "streamRelease", "recognizerRelease"), backend.events)
        assertNull(result.failure)
        assertEquals(exact, result.text)
        assertTrue(result.cleanupConfirmed)
        assertTrue(result.decodeCompleted)
        assertEquals(pcm.size, result.consumedBytes)
        assertArrayEquals(floatArrayOf(0f, -1f, 32767f / 32768f, -1f / 32768f),
            requireNotNull(backend.acceptedSnapshot), 0f)
        assertWiped(backend)
    }

    @Test fun standaloneCleanupIsNotStreamOnlyAndConstructionUncertaintyStaysFailClosed() {
        for (stage in listOf("load", "stream", "accept", "decode", "text", "streamRelease", "recognizerRelease")) {
            for (linkage in listOf(false, true)) {
                val backend = NativeBoundary(exact, setOf(stage), linkage)
                val result = standalone(backend)
                assertNull(result.text)
                assertEquals(stage !in setOf("load", "stream", "streamRelease", "recognizerRelease"),
                    result.cleanupConfirmed)
                assertEquals(when (stage) {
                    "load" -> KoreanSpeechFailure.LOAD_FAILED
                    "streamRelease", "recognizerRelease" -> KoreanSpeechFailure.CLEANUP_FAILED
                    else -> KoreanSpeechFailure.DECODE_FAILED
                }, result.failure)
                if (stage != "load") assertEquals("recognizerRelease", backend.events.last())
                if (backend.acceptedSamples != null) assertWiped(backend)
            }
        }
    }

    @Test fun standaloneInvalidMissingAndCanceledInputsDoNotLoadAnEngine() {
        for (size in listOf(0, -2, pcm.size - 1, pcm.size + 2)) {
            val backend = NativeBoundary(exact)
            val result = KoreanSpeechRecognizer.decode(pcm, size, backend, { 0L })
            assertEquals(KoreanSpeechFailure.INVALID_PCM, result.failure)
            assertTrue(result.cleanupConfirmed)
            assertTrue(backend.events.isEmpty())
        }
        val canceled = NativeBoundary(exact)
        val canceledResult = standalone(canceled) { true }
        assertEquals(KoreanSpeechFailure.CANCELED, canceledResult.failure)
        assertTrue(canceled.events.isEmpty())
        val missing = NativeBoundary(exact).apply { available = false }
        val missingResult = standalone(missing)
        assertEquals(KoreanSpeechFailure.MODEL_MISSING, missingResult.failure)
        assertTrue(missingResult.cleanupConfirmed)
        assertEquals(listOf("models"), missing.events)
    }

    @Test fun standaloneCancellationDuringDecodeOrFullCloseStillWaitsForBothReleases() {
        for (duringClose in listOf(false, true)) {
            var canceled = false
            val backend = NativeBoundary(exact).apply {
                if (duringClose) onRelease = { canceled = true } else onDecode = { canceled = true }
            }
            val result = standalone(backend) { canceled }
            assertEquals(KoreanSpeechFailure.CANCELED, result.failure)
            assertNull(result.text)
            assertTrue(result.cleanupConfirmed)
            assertEquals(listOf("streamRelease", "recognizerRelease"), backend.events.takeLast(2))
            assertWiped(backend)
        }
    }

    @Test fun repeatedNonCommandsUseOneEngineButNewReleasedStreamsBeforeExactSingleUseHandoff() {
        val backend = NativeBoundary("")
        val session = ProductVoiceSession()
        val owner = prepare(session, backend)
        assertEquals(listOf("models", "load"), backend.events)
        assertFalse(session.cleanupConfirmed)
        for ((index, text) in listOf("", "...", "오늘 날씨 어때", "아까 $exact 라고 했어", exact).withIndex()) {
            backend.finalText = text
            recognizing(session)
            backend.onDecode = {
                assertTrue(session.microphoneReleased)
                assertFalse(session.cleanupConfirmed)
                assertFalse(session.beginCapture())
                assertEquals(index, backend.events.count { it == "streamRelease" })
                assertFalse(backend.events.contains("recognizerRelease"))
            }
            val result = owner.decode(pcm, pcm.size)
            assertEquals(index > 0, result.modelReused)
            assertTrue(result.streamCleanupConfirmed)
            assertWiped(backend)
            val decision = session.acceptRecognition(result, pcm.size, 0, 2_000)
            assertEquals(if (text == exact) ProductVoiceSession.Decision.ACCEPTED else ProductVoiceSession.Decision.WAIT,
                decision)
            assertFalse(session.cleanupConfirmed)
        }
        assertEquals(1, backend.events.count { it == "load" })
        assertEquals(5, backend.events.count { it == "stream" })
        assertEquals(5, backend.events.count { it == "streamRelease" })
        val cleanup = owner.close()
        assertTrue(cleanup.recognizerCleanupConfirmed)
        assertSame(cleanup, owner.close())
        assertEquals(1, backend.events.count { it == "recognizerRelease" })
        session.recognizerClosed(cleanup)
        val completion = requireNotNull(session.complete(2_001))
        val gate = requireNotNull(completion.gate)
        assertTrue(completion.cleanupConfirmed)
        assertNull(gate.acceptedConfidence)
        assertTrue(gate.takeForDispatch(6_999, completion.microphoneReleased, completion.cleanupConfirmed))
        assertFalse(gate.takeForDispatch(6_999, true, true))
        assertNull(session.complete(7_000))
        assertEquals(KoreanSpeechFailure.CLEANUP_FAILED, owner.decode(pcm, pcm.size).failure)
        assertEquals(5, backend.events.count { it == "stream" })
    }

    @Test fun offAndParkLossDuringLoadNeverOpenCaptureAndAwaitActualRelease() {
        for (reason in listOf("PRODUCT_VOICE_NOTIFICATION_STOP", "FRUNK_EXPLICIT_P_REQUIRED", "MIC_PERMISSION_REVOKED")) {
            val session = ProductVoiceSession()
            assertTrue(session.start())
            assertTrue(session.beginPreparation())
            val backend = NativeBoundary(exact).apply {
                onLoad = {
                    session.stop(reason)
                    assertFalse(session.cleanupConfirmed)
                    assertFalse(session.beginCapture())
                    assertFalse(events.contains("recognizerRelease"))
                }
            }
            val preparation = KoreanSpeechRecognizer.prepare(backend, { 1_000L }) { session.stopReason.get() != null }
            session.preparationFinished(preparation.owner != null, preparation.recognizerCleanupConfirmed, preparation.failure)
            assertNull(preparation.owner)
            assertEquals(KoreanSpeechFailure.CANCELED, preparation.failure)
            assertEquals(listOf("models", "load", "recognizerRelease"), backend.events)
            assertTrue(session.cleanupConfirmed)
            assertFalse(session.beginCapture())
            val completion = requireNotNull(session.complete(2_000))
            assertNull(completion.gate)
            assertEquals(reason, completion.reason)
        }
    }

    @Test fun offAndReadinessLossDuringPreparedDecodeSealLateSuccessWithoutConcurrentEngineRelease() {
        for (reason in listOf("PRODUCT_VOICE_NOTIFICATION_STOP", "PRODUCT_VOICE_OWNER_LOST",
            "FRUNK_EXPLICIT_P_REQUIRED", "MIC_PERMISSION_REVOKED")) {
            val session = ProductVoiceSession()
            val backend = NativeBoundary(exact)
            val owner = prepare(session, backend)
            recognizing(session)
            backend.onDecode = {
                session.stop(reason)
                assertFalse(session.cleanupConfirmed)
                assertFalse(backend.events.contains("recognizerRelease"))
            }
            val result = owner.decode(pcm, pcm.size) { session.stopReason.get() != null }
            assertNull(result.text)
            assertEquals(KoreanSpeechFailure.CANCELED, result.failure)
            assertTrue(result.streamCleanupConfirmed)
            assertEquals("streamRelease", backend.events.last())
            assertFalse(backend.events.contains("text"))
            assertWiped(backend)
            assertEquals(ProductVoiceSession.Decision.STOP, session.acceptRecognition(result, pcm.size, 0, 2_000))
            assertFalse(session.cleanupConfirmed)
            session.recognizerClosed(owner.close())
            val completion = requireNotNull(session.complete(2_001))
            assertTrue(completion.cleanupConfirmed)
            assertNull(completion.gate)
            assertEquals(reason, completion.reason)
        }
    }

    @Test fun preparedConstructionDecodeAndStreamReleaseFailuresCannotBecomeWaitOrAuthorize() {
        for (stage in listOf("stream", "accept", "decode", "text", "streamRelease")) {
            for (linkage in listOf(false, true)) {
                val session = ProductVoiceSession()
                val backend = NativeBoundary(exact, setOf(stage), linkage)
                val owner = prepare(session, backend)
                recognizing(session)
                val result = owner.decode(pcm, pcm.size)
                assertNull(result.text)
                assertEquals(stage !in setOf("stream", "streamRelease"), result.streamCleanupConfirmed)
                assertFalse(backend.events.contains("recognizerRelease"))
                assertEquals(ProductVoiceSession.Decision.STOP, session.acceptRecognition(result, pcm.size, 0, 2_000))
                val cleanup = owner.close()
                assertTrue(cleanup.recognizerCleanupConfirmed)
                session.recognizerClosed(cleanup)
                val completion = requireNotNull(session.complete(2_001))
                assertNull(completion.gate)
                assertEquals(stage !in setOf("stream", "streamRelease"), completion.cleanupConfirmed)
                assertEquals(if (completion.cleanupConfirmed) "PRODUCT_VOICE_DECODE_FAILED" else ProductVoiceSession.CLEANUP_FAILED,
                    completion.reason)
                if (backend.acceptedSamples != null) assertWiped(backend)
            }
        }
    }

    @Test fun engineCloseFailureAfterExactResultCannotBeRepairedByDuplicateClose() {
        for (linkage in listOf(false, true)) {
            val session = ProductVoiceSession()
            val backend = NativeBoundary(exact, setOf("recognizerRelease"), linkage)
            val owner = prepare(session, backend)
            recognizing(session)
            val result = owner.decode(pcm, pcm.size)
            assertEquals(ProductVoiceSession.Decision.ACCEPTED, session.acceptRecognition(result, pcm.size, 0, 2_000))
            val cleanup = owner.close()
            assertFalse(cleanup.recognizerCleanupConfirmed)
            assertTrue(cleanup.streamCleanupConfirmed)
            assertSame(cleanup, owner.close())
            assertEquals(1, backend.events.count { it == "recognizerRelease" })
            session.recognizerClosed(cleanup)
            val completion = requireNotNull(session.complete(2_001))
            assertNull(completion.gate)
            assertFalse(completion.cleanupConfirmed)
            assertEquals(ProductVoiceSession.CLEANUP_FAILED, completion.reason)
        }
    }

    @Test fun readinessLossDuringOwnerCloseRevokesAlreadyAcceptedGate() {
        val session = ProductVoiceSession()
        val backend = NativeBoundary(exact)
        val owner = prepare(session, backend)
        recognizing(session)
        val result = owner.decode(pcm, pcm.size)
        assertEquals(ProductVoiceSession.Decision.ACCEPTED, session.acceptRecognition(result, pcm.size, 0, 2_000))
        backend.onRelease = { session.stop("FRUNK_EXPLICIT_P_REQUIRED") }
        session.recognizerClosed(owner.close())
        val completion = requireNotNull(session.complete(2_001))
        assertTrue(completion.cleanupConfirmed)
        assertNull(completion.gate)
        assertEquals("FRUNK_EXPLICIT_P_REQUIRED", completion.reason)
    }

    @Test fun preparedMissingAndFailedLoadKeepCleanAndUnknownOwnershipDistinct() {
        for (missing in listOf(false, true)) {
            val session = ProductVoiceSession()
            session.start()
            session.beginPreparation()
            val backend = NativeBoundary(exact, if (missing) emptySet() else setOf("load")).apply {
                available = !missing
            }
            val preparation = KoreanSpeechRecognizer.prepare(backend, { 1_000L })
            session.preparationFinished(preparation.owner != null, preparation.recognizerCleanupConfirmed, preparation.failure)
            assertNull(preparation.owner)
            assertFalse(session.beginCapture())
            assertEquals(missing, preparation.recognizerCleanupConfirmed)
            val completion = requireNotNull(session.complete(2_000))
            assertEquals(missing, completion.cleanupConfirmed)
            assertEquals(if (missing) "PRODUCT_VOICE_MODEL_MISSING" else ProductVoiceSession.CLEANUP_FAILED,
                completion.reason)
        }
    }

    @Test fun cancellationTogetherWithReleaseUncertaintyRetainsReservationForBothApis() {
        var canceled = false
        val standaloneBackend = NativeBoundary(exact, setOf("streamRelease", "recognizerRelease")).apply {
            onDecode = { canceled = true }
        }
        val standaloneResult = standalone(standaloneBackend) { canceled }
        assertNull(standaloneResult.text)
        assertFalse(standaloneResult.cleanupConfirmed)
        assertEquals(KoreanSpeechFailure.CANCELED, standaloneResult.failure)
        assertEquals(listOf("streamRelease", "recognizerRelease"), standaloneBackend.events.takeLast(2))
        assertWiped(standaloneBackend)
        val session = ProductVoiceSession()
        val backend = NativeBoundary(exact, setOf("streamRelease", "recognizerRelease"))
        val owner = prepare(session, backend)
        recognizing(session)
        backend.onDecode = { session.stop("PRODUCT_VOICE_NOTIFICATION_STOP") }
        val result = owner.decode(pcm, pcm.size) { session.stopReason.get() != null }
        assertNull(result.text)
        assertFalse(result.streamCleanupConfirmed)
        assertEquals(ProductVoiceSession.Decision.STOP, session.acceptRecognition(result, pcm.size, 0, 2_000))
        session.recognizerClosed(owner.close())
        val completion = requireNotNull(session.complete(2_001))
        assertFalse(completion.cleanupConfirmed)
        assertNull(completion.gate)
        assertEquals(ProductVoiceSession.CLEANUP_FAILED, completion.reason)
    }

    @Test fun singleNativeFinalTextKeepsWholePhraseNormalizationAndCancelFirstWithoutConfidence() {
        for (canceled in listOf(false, true)) {
            val session = ProductVoiceSession()
            val backend = NativeBoundary(if (canceled) "$exact 취소" else "프렁크, 열어줘!")
            val owner = prepare(session, backend)
            recognizing(session)
            val result = owner.decode(pcm, pcm.size)
            assertEquals(if (canceled) ProductVoiceSession.Decision.STOP else ProductVoiceSession.Decision.ACCEPTED,
                session.acceptRecognition(result, pcm.size, 0, 2_000))
            session.recognizerClosed(owner.close())
            val completion = requireNotNull(session.complete(2_001))
            assertTrue(completion.cleanupConfirmed)
            if (canceled) {
                assertNull(completion.gate)
                assertEquals("FRUNK_VOICE_CANCELED", completion.reason)
            } else {
                assertNull(requireNotNull(completion.gate).acceptedConfidence)
            }
        }
    }

    @Test fun stopDuringStreamReleaseDiscardsAlreadyProducedTextAndWaitsForEngineClose() {
        val session = ProductVoiceSession()
        val backend = NativeBoundary(exact)
        val owner = prepare(session, backend)
        recognizing(session)
        backend.onStreamRelease = {
            assertTrue(backend.events.contains("text"))
            session.stop("PRODUCT_VOICE_NOTIFICATION_STOP")
            assertFalse(backend.events.contains("recognizerRelease"))
        }
        val result = owner.decode(pcm, pcm.size) { session.stopReason.get() != null }
        assertNull(result.text)
        assertEquals(KoreanSpeechFailure.CANCELED, result.failure)
        assertTrue(result.streamCleanupConfirmed)
        assertEquals(ProductVoiceSession.Decision.STOP, session.acceptRecognition(result, pcm.size, 0, 2_000))
        assertFalse(session.cleanupConfirmed)
        session.recognizerClosed(owner.close())
        val completion = requireNotNull(session.complete(2_001))
        assertTrue(completion.cleanupConfirmed)
        assertNull(completion.gate)
        assertEquals("PRODUCT_VOICE_NOTIFICATION_STOP", completion.reason)
    }

    internal class VadBoundary(
        private val failLoad: Int = 0,
        private val failRelease: Int = 0,
    ) : ProductVoiceModels.Backend {
        var loads = 0
        val releases = mutableListOf<Int>()
        val resets = mutableListOf<Int>()
        override fun load(config: com.k2fsa.sherpa.onnx.VadModelConfig): ProductVoiceModels.Detector {
            val id = ++loads
            val silero = config.sileroVadModelConfig
            assertEquals(16_000, config.sampleRate)
            assertEquals(512, silero.windowSize)
            assertEquals(if (id == 1) 0.42f else 0.50f, silero.threshold, 0f)
            assertEquals(0.096f, silero.minSpeechDuration, 0f)
            assertEquals(if (id == 1) 0.640f else 0.224f, silero.minSilenceDuration, 0f)
            if (failLoad == id) throw UnsatisfiedLinkError()
            return object : ProductVoiceModels.Detector {
                var windows = 0
                override fun reset() { resets += id; windows = 0 }
                override fun accept(window: FloatArray) = when (++windows) {
                    in 5..24 -> ProductVad.State.SPEECH
                    50 -> ProductVad.State.END
                    else -> ProductVad.State.QUIET
                }
                override fun release() {
                    releases += id
                    if (failRelease == id) error("release")
                }
            }
        }
    }

    private fun models(asr: NativeBoundary, vad: VadBoundary, deferLocal: Boolean = false,
        canceled: () -> Boolean = { false }) =
        ProductVoiceModels.prepare(asr, vad, { 0L }, SpeechCommandPhrases, deferLocal, canceled)

    @Test fun fileModelsPublishOnlyAfterCompleteCopyAndReuseVerifiedSizes() {
        val root = java.nio.file.Files.createTempDirectory("zipformer-host").toFile()
        val config = KoreanSpeechRecognizer.config().modelConfig
        val names = listOf(config.transducer.encoder, config.transducer.decoder, config.transducer.joiner,
            config.tokens, config.bpeVocab).map { java.io.File(it).name }
        val sizes = names.associateWith { it.length.toLong() }
        assertNull(KoreanSpeechRecognizer.unpack({ root }, sizes) { name ->
            if (name == names.last()) throw java.io.IOException()
            name.byteInputStream()
        })
        assertNull(KoreanSpeechRecognizer.unpack({ root }, sizes) { "short".byteInputStream() })
        val incomplete = root.resolve("sherpa-zipformer-ko-v1")
        assertFalse(incomplete.resolve(".complete").exists())
        assertEquals(0L, incomplete.resolve("${names.last()}.part").length())
        val dir = requireNotNull(KoreanSpeechRecognizer.unpack({ root }, sizes) {
            assertEquals(names.last(), it)
            it.byteInputStream()
        })
        val files = KoreanSpeechRecognizer.config(dir.absolutePath).modelConfig
        for (path in listOf(files.transducer.encoder, files.transducer.decoder, files.transducer.joiner,
            files.tokens, files.bpeVocab)) {
            val file = java.io.File(path)
            assertEquals(dir, file.parentFile)
            assertEquals(file.name, file.readText())
        }
        assertEquals(dir, KoreanSpeechRecognizer.unpack({ root }, sizes) { error("중복 전개") })
        val invalid = sizes + (names.last() to sizes.getValue(names.last()) + 1)
        assertNull(KoreanSpeechRecognizer.unpack({ root }, invalid) { throw java.io.IOException() })
        assertNull(KoreanSpeechRecognizer.unpack({ throw SecurityException() }, sizes) { error("접근 불가") })
    }

    @Test fun preloadSelectsLocalBeforeCaptureUnlessBothRegisteredAndOnline() = runBlocking {
        for (status in OpenAiKeyStatus.entries) for (online in listOf(true, false)) {
            val eager = status != OpenAiKeyStatus.REGISTERED || !online
            val asr = NativeBoundary(exact)
            val vad = VadBoundary()
            val preload = ProductVoicePreload(SpeechCommandPhrases)
            preload.start(this) { canceled ->
                models(asr, vad, ProductVoicePreload.deferLocal(status) {
                    check(status == OpenAiKeyStatus.REGISTERED)
                    online
                }, canceled)
            }
            val owner = requireNotNull(preload.take(true)?.owner)
            assertEquals(2, vad.loads)
            assertEquals(if (eager) 1 else 0, asr.events.count { it == "load" })
            assertNull(owner.beforeCapture(status, { online }) { false })
            assertEquals(if (eager) 1 else 0, asr.events.count { it == "load" })
            // 재대기 직전 음영으로 전환해도 마이크 개방 전 한 번만 준비한다.
            assertNull(owner.beforeCapture(status, { false }) { false })
            assertEquals(1, asr.events.count { it == "load" })
            assertTrue(owner.close().recognizerCleanupConfirmed)
            assertEquals(listOf(2, 1), vad.releases)
        }
        assertFalse(ProductVoicePreload.deferLocal(OpenAiKeyStatus.REGISTERED) { throw SecurityException() })
        assertFalse(ProductVoicePreload.deferLocal(OpenAiKeyStatus.REGISTERED) { throw IllegalStateException() })
    }

    @Test fun liveNeverLoadsLocalAndAllFallbacksReuseOneLeaseOwner() = runBlocking {
        for (mode in listOf("live", "offline", "disconnect", "401", "timeout", "empty", "error")) {
            val asr = NativeBoundary(exact)
            val vad = VadBoundary()
            val owner = requireNotNull(models(asr, vad, deferLocal = true).owner)
            repeat(2) { index ->
                val turn = SyntheticVoiceTurn(SyntheticLiveSocket(if (mode == "empty") "" else exact, mode),
                    models = owner)
                turn.capture(this)
                if (index == 0 && mode in listOf("live", "timeout", "empty", "error")) {
                    assertTrue(asr.events.isEmpty())
                }
                assertTrue(turn.buffer.verify())
                val result = turn.decode()
                assertEquals(mode, exact, result.text)
                assertEquals(mode != "live" && index == 1, result.modelReused)
                assertEquals(if (mode == "live") 0 else 1, asr.events.count { it == "load" })
                turn.buffer.clear()
            }
            val cleanup = owner.close()
            assertTrue(cleanup.streamCleanupConfirmed && cleanup.recognizerCleanupConfirmed)
            assertEquals(listOf(2, 1), vad.releases)
            if (mode == "live") assertTrue(asr.events.isEmpty()) else {
                assertEquals(1, asr.events.count { it == "recognizerRelease" })
                assertEquals(2, asr.events.count { it == "streamRelease" })
            }
        }
    }

    @Test fun earlyFailuresStartLocalBeforeAudioAndVadRunsDuringNativeLoad() = runBlocking {
        for (mode in listOf("no-key", "corrupt", "offline", "401", "disconnect", "connect-timeout")) {
            val asr = NativeBoundary(exact)
            val vad = VadBoundary()
            val entered = CompletableDeferred<Unit>()
            val resume = CountDownLatch(1)
            asr.onLoad = { entered.complete(Unit); check(resume.await(5, TimeUnit.SECONDS)) }
            val owner = requireNotNull(models(asr, vad, deferLocal = true).owner)
            val turn = SyntheticVoiceTurn(SyntheticLiveSocket(mode = mode), models = owner)
            try {
                assertTrue(turn.beforeStart(this) { true })
                withTimeout(4000) { entered.await() }
                turn.feed()
                assertTrue(turn.buffer.verify())
                assertEquals(listOf("models", "load"), asr.events)
                val decoded = async(Dispatchers.IO) { turn.decode() }
                resume.countDown()
                val result = decoded.await()
                assertEquals(exact, result.text)
                assertEquals(turn.buffer.bytes, result.consumedBytes)
                assertEquals(1, asr.events.count { it == "load" })
                assertEquals(1, asr.events.count { it == "decode" })
            } finally {
                resume.countDown()
                turn.route.close()
                turn.buffer.clear()
                assertTrue(owner.close().recognizerCleanupConfirmed)
                assertEquals(1, asr.events.count { it == "recognizerRelease" })
            }
        }
    }

    @Test fun unavailableLocalAfterEarlyFailureSealsBeforeAnySpeech() = runBlocking {
        for (missing in listOf(false, true)) {
            val asr = NativeBoundary(exact, setOf("load")).apply { available = !missing }
            val vad = VadBoundary()
            val owner = requireNotNull(models(asr, vad, deferLocal = true).owner)
            val turn = SyntheticVoiceTurn(SyntheticLiveSocket(mode = "disconnect"), models = owner)
            val started = turn.beforeStart(this) {
                val failure = withTimeout(4000) { turn.preparationFailure.await() }
                assertEquals(if (missing) KoreanSpeechFailure.MODEL_MISSING else KoreanSpeechFailure.LOAD_FAILED, failure)
                true
            }
            assertFalse(started)
            turn.route.close()
            assertEquals(0, turn.socket.audio.size())
            assertFalse("stream" in asr.events)
            assertEquals(missing, owner.close().recognizerCleanupConfirmed)
            assertEquals(listOf(2, 1), vad.releases)
        }
    }

    @Test fun canceledParallelLoadMustReturnAndReleaseBeforeCleanupCanBeConfirmed() = runBlocking {
        for (releaseFails in listOf(false, true)) {
            val asr = NativeBoundary(exact, if (releaseFails) setOf("recognizerRelease") else emptySet())
            val vad = VadBoundary()
            val entered = CompletableDeferred<Unit>()
            val closing = CompletableDeferred<Unit>()
            val resume = CountDownLatch(1)
            asr.onLoad = { entered.complete(Unit); check(resume.await(5, TimeUnit.SECONDS)) }
            val owner = requireNotNull(ProductVoiceModels.prepare(asr, vad, {
                if (entered.isCompleted) closing.complete(Unit)
                0L
            }, SpeechCommandPhrases, deferLocal = true) { false }.owner)
            val turn = SyntheticVoiceTurn(SyntheticLiveSocket(mode = "disconnect"), models = owner)
            try {
                assertTrue(turn.beforeStart(this) { true })
                withTimeout(4000) { entered.await() }
                turn.stopped = true
                turn.route.abort()
                turn.route.close()
                val drain = async(Dispatchers.IO) { owner.close() }
                withTimeout(4000) { closing.await() }
                assertFalse(drain.isCompleted)
                assertFalse("recognizerRelease" in asr.events)
                resume.countDown()
                val cleanup = drain.await()
                assertSame(cleanup, owner.close())
                assertEquals(!releaseFails, cleanup.recognizerCleanupConfirmed)
                assertEquals(listOf(2, 1), vad.releases)
                assertEquals(1, asr.events.count { it == "recognizerRelease" })
                assertFalse("stream" in asr.events)
            } finally { resume.countDown() }
        }
    }

    @Test fun lazyLoadFailureOrCancellationNeverPublishesALateCommand() = runBlocking {
        for (failure in listOf("load", "recognizerRelease", "expired", "off")) {
            val asr = NativeBoundary(exact, setOf(failure))
            val vad = VadBoundary()
            val owner = requireNotNull(models(asr, vad, deferLocal = true).owner)
            val session = ProductVoiceSession()
            session.start(); session.beginPreparation(); session.preparationFinished(true, false, null)
            assertTrue(session.beginCapture())
            // commit 후 오류는 병렬 준비가 아니라 decode 내부에서 첫 로드를 수행한다.
            val turn = SyntheticVoiceTurn(SyntheticLiveSocket(mode = "error"), models = owner)
            turn.capture(this)
            session.captureFinished(true, true)
            assertTrue(turn.buffer.verify() && session.beginRecognition())
            asr.onLoad = {
                if (failure == "expired") turn.elapsed += 10_000
                else { turn.stopped = true; session.stop("DISABLED") }
            }
            val result = turn.decode()
            assertNull(result.text)
            assertFalse("stream" in asr.events)
            assertEquals(if (failure == "expired") ProductVoiceSession.Decision.WAIT else ProductVoiceSession.Decision.STOP,
                session.acceptRecognition(result, turn.buffer.bytes, 0, turn.elapsed))
            if (failure == "expired") {
                assertTrue(session.canCapture)
                session.stop("DISABLED")
            }
            session.recognizerClosed(owner.close())
            val completion = requireNotNull(session.complete(turn.elapsed))
            assertNull(completion.gate)
            assertEquals(listOf(2, 1), vad.releases)
            assertEquals(if (failure == "load") 0 else 1, asr.events.count { it == "recognizerRelease" })
            if (failure == "load" || failure == "recognizerRelease") {
                assertFalse(completion.cleanupConfirmed)
                assertEquals(ProductVoiceSession.CLEANUP_FAILED, completion.reason)
            } else assertTrue(completion.cleanupConfirmed)
        }
    }

    @Test fun eitherVadConstructorFailureClosesKnownOwnersButCannotReturnReservation() {
        for (id in 1..2) {
            val asr = NativeBoundary(exact)
            val vad = VadBoundary(failLoad = id)
            val preparation = models(asr, vad)
            assertNull(preparation.owner)
            assertEquals(KoreanSpeechFailure.LOAD_FAILED, preparation.failure)
            assertFalse(preparation.recognizerCleanupConfirmed)
            assertEquals((1 until id).toList(), vad.releases)
            assertEquals(1, asr.events.count { it == "recognizerRelease" })
            val session = ProductVoiceSession()
            session.start()
            session.beginPreparation()
            session.preparationFinished(false, preparation.recognizerCleanupConfirmed, preparation.failure)
            assertFalse(session.canCapture)
            val result = requireNotNull(session.complete(10))
            assertNull(result.gate)
            assertEquals(ProductVoiceSession.CLEANUP_FAILED, result.reason)
        }
    }

    @Test fun cancellationDuringVadPreparationReleasesExactlyTheOwnersAlreadyCreated() {
        for (stopAfter in 0..2) {
            val asr = NativeBoundary(exact)
            val vad = VadBoundary()
            val preparation = models(asr, vad) { vad.loads >= stopAfter }
            assertNull(preparation.owner)
            assertEquals(KoreanSpeechFailure.CANCELED, preparation.failure)
            assertTrue(preparation.recognizerCleanupConfirmed)
            assertEquals((stopAfter downTo 1).toList(), vad.releases)
            assertEquals(if (stopAfter == 0) 0 else 1, asr.events.count { it == "recognizerRelease" })
        }
        val vad = VadBoundary(failRelease = 1)
        assertFalse(models(NativeBoundary(exact), vad) { vad.loads == 1 }.recognizerCleanupConfirmed)
    }

    @Test fun verifiedSlicesReuseOnlyThisLeaseAndEitherVadCloseFailureRevokesExactCommand() {
        for (fail in 0..2) {
            val asr = NativeBoundary("일반 발화")
            val vad = VadBoundary(failRelease = fail)
            val session = ProductVoiceSession()
            session.start()
            session.beginPreparation()
            val prepared = models(asr, vad)
            val owner = requireNotNull(prepared.owner)
            session.preparationFinished(true, prepared.recognizerCleanupConfirmed, prepared.failure)
            val data = ByteArray(2112 * 32)
            for (i in 0 until 960 * 32 step 2) data[i + 1] = 12
            repeat(2) { attempt ->
                assertTrue(session.beginCapture())
                val utterance = ProductUtteranceBuffer(owner)
                for (i in data.indices step 640) {
                    val count = minOf(640, data.size - i)
                    utterance.append(data, count, (i + count) / 32L, i)
                }
                session.captureFinished(true, true)
                assertThrows(IllegalStateException::class.java) { owner.decode(utterance) { false } }
                assertTrue(utterance.verify())
                assertTrue(session.beginRecognition())
                if (attempt == 1) asr.finalText = exact
                val decoded = owner.decode(utterance) { false }
                assertEquals(1600 * 32, decoded.consumedBytes)
                assertEquals(attempt > 0, decoded.modelReused)
                val decision = session.acceptRecognition(decoded, utterance.bytes, 0, 2500)
                assertEquals(if (attempt == 0) ProductVoiceSession.Decision.WAIT else
                    ProductVoiceSession.Decision.ACCEPTED, decision)
                utterance.clear()
            }
            assertFalse(session.cleanupConfirmed)
            val cleanup = owner.close()
            assertSame(cleanup, owner.close())
            assertThrows(IllegalStateException::class.java) { owner.reset() }
            assertEquals(listOf(1, 2, 1, 2), vad.resets)
            assertEquals(listOf(2, 1), vad.releases)
            assertEquals(1, asr.events.count { it == "recognizerRelease" })
            assertEquals(2, asr.events.count { it == "streamRelease" })
            session.recognizerClosed(cleanup)
            val completion = requireNotNull(session.complete(2600))
            assertEquals(fail == 0, completion.cleanupConfirmed)
            assertEquals(fail == 0, completion.gate != null)
            if (fail != 0) assertEquals(ProductVoiceSession.CLEANUP_FAILED, completion.reason)
        }
    }

    @Test fun onlyTheFirstFreshOwnerCanTakeTheInFlightPreparationAndStartAudio() = runBlocking {
        val asr = NativeBoundary(exact)
        val vad = VadBoundary()
        val preload = ProductVoicePreload(SpeechCommandPhrases)
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val session = ProductVoiceSession()
        session.start()
        preload.start(this) {
            started.countDown()
            check(resume.await(5, TimeUnit.SECONDS))
            models(asr, vad)
        }
        preload.start(this) { error("중복 로드") }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertNull(preload.take(ready = false))
            assertFalse(session.beginCapture())
            assertTrue(session.beginPreparation())
            val transferred = async(start = CoroutineStart.UNDISPATCHED) { preload.take(ready = true) }
            assertFalse(transferred.isCompleted)
            assertFalse(session.beginCapture())
            assertNull(preload.take(ready = true))
            resume.countDown()
            val result = requireNotNull(transferred.await())
            session.preparationFinished(true, result.recognizerCleanupConfirmed, result.failure)
            assertTrue(session.beginCapture())
            session.captureFinished(true, true)
            assertTrue(preload.closeUnclaimed())
            assertTrue(vad.releases.isEmpty())
            assertFalse(session.cleanupConfirmed)
            session.recognizerClosed(requireNotNull(result.owner).close())
            assertTrue(session.cleanupConfirmed)
            assertEquals(listOf(2, 1), vad.releases)
            assertEquals(1, asr.events.count { it == "load" })
        } finally { resume.countDown() }
    }

    @Test fun unclaimedModelsWaitForNativeReturnOnSealAndNeverBecomeAnotherLeasesModels() = runBlocking {
        for (completed in listOf(false, true)) {
            for (failedRelease in 0..2) {
                val asr = NativeBoundary(exact)
                val vad = VadBoundary(failRelease = failedRelease)
                val ready = CountDownLatch(1)
                val resume = CountDownLatch(1)
                val preload = ProductVoicePreload(SpeechCommandPhrases)
                preload.start(this) { sealed ->
                    val loaded = models(asr, vad)
                    ready.countDown()
                    if (!completed) {
                        check(resume.await(5, TimeUnit.SECONDS))
                        check(sealed())
                    }
                    loaded
                }
                try {
                    assertTrue(ready.await(5, TimeUnit.SECONDS))
                    preload.seal()
                    val drain = async(start = CoroutineStart.UNDISPATCHED) { preload.closeUnclaimed() }
                    if (!completed) {
                        assertFalse(drain.isCompleted)
                        assertTrue(vad.releases.isEmpty())
                    }
                    assertNull(preload.take(ready = true))
                    resume.countDown()
                    val clean = drain.await()
                    assertEquals(failedRelease == 0, clean)
                    assertEquals(listOf(2, 1), vad.releases)
                    assertEquals(1, asr.events.count { it == "recognizerRelease" })
                    preload.start(this) { error("봉인 후 재시작") }
                    assertNull(preload.take(ready = true))
                } finally { resume.countDown() }
            }
        }
    }

    @Test fun missingAndUncertainPreparesNeverRetryOrReportUnconfirmedCleanupAsSuccess() = runBlocking {
        val missing = ProductVoicePreload(SpeechCommandPhrases)
        val backend = NativeBoundary(exact).apply { available = false }
        missing.start(this) { models(backend, VadBoundary()) }
        val result = requireNotNull(missing.take(true))
        assertNull(result.owner)
        assertEquals(KoreanSpeechFailure.MODEL_MISSING, result.failure)
        assertTrue(result.recognizerCleanupConfirmed)
        assertNull(missing.take(true))
        val failed = ProductVoicePreload(SpeechCommandPhrases)
        failed.start(this) { models(NativeBoundary(exact), VadBoundary(failLoad = 2)) }
        assertFalse(failed.closeUnclaimed())
        assertNull(failed.take(true))
        val unexpected = ProductVoicePreload(SpeechCommandPhrases)
        unexpected.start(this) { throw UnsatisfiedLinkError() }
        assertFalse(unexpected.closeUnclaimed())
        assertFalse(unexpected.closeUnclaimed())
    }

    private fun prepare(session: ProductVoiceSession, backend: NativeBoundary): PreparedKoreanSpeechRecognizer {
        assertTrue(session.start())
        assertTrue(session.beginPreparation())
        val preparation = KoreanSpeechRecognizer.prepare(backend, { 1_000L }) { session.stopReason.get() != null }
        session.preparationFinished(preparation.owner != null, preparation.recognizerCleanupConfirmed, preparation.failure)
        assertNull(preparation.failure)
        return requireNotNull(preparation.owner)
    }

    private fun recognizing(session: ProductVoiceSession) {
        assertTrue(session.beginCapture())
        session.captureFinished(released = true, clean = true)
        assertTrue(session.beginRecognition())
    }

    private fun standalone(backend: NativeBoundary, canceled: () -> Boolean = { false }) =
        KoreanSpeechRecognizer.decode(pcm, pcm.size, backend, { 1_000L }, canceled = canceled)

    private fun assertWiped(backend: NativeBoundary) {
        assertTrue("변환 PCM은 실제 native 반환·stream 해제 후 지워져야 한다",
            requireNotNull(backend.acceptedSamples).all { it == 0f })
    }

    internal class NativeBoundary(
        var finalText: String,
        private val failures: Set<String> = emptySet(),
        private val linkage: Boolean = false,
        private val expectedHotwords: String = SpeechCommandPhrases.sherpaHotwords,
    ) : KoreanSpeechRecognizer.Backend {
        val events = mutableListOf<String>()
        var available = true
        var onLoad: () -> Unit = {}
        var onDecode: () -> Unit = {}
        var onStreamRelease: () -> Unit = {}
        var onRelease: () -> Unit = {}
        var acceptedSamples: FloatArray? = null
        var acceptedSnapshot: FloatArray? = null

        private fun enter(stage: String) {
            events += stage
            if (stage in failures) {
                if (linkage) throw UnsatisfiedLinkError("Injected native boundary failure")
                throw IllegalStateException("Injected native boundary failure")
            }
        }

        override fun modelsAvailable(): Boolean { enter("models"); return available }
        override fun load(): KoreanSpeechRecognizer.Recognizer {
            enter("load")
            onLoad()
            return object : KoreanSpeechRecognizer.Recognizer {
                override fun createStream(hotwords: String): KoreanSpeechRecognizer.Stream {
                    assertEquals(expectedHotwords, hotwords)
                    enter("stream")
                    return object : KoreanSpeechRecognizer.Stream {
                        override fun accept(samples: FloatArray, sampleRate: Int) {
                            acceptedSamples = samples
                            acceptedSnapshot = samples.copyOf()
                            assertEquals(16_000, sampleRate)
                            enter("accept")
                        }
                        override fun release() { enter("streamRelease"); onStreamRelease() }
                    }
                }
                override fun decode(stream: KoreanSpeechRecognizer.Stream) { enter("decode"); onDecode() }
                override fun text(stream: KoreanSpeechRecognizer.Stream): String { enter("text"); return finalText }
                override fun release() { enter("recognizerRelease"); onRelease() }
            }
        }
    }
}
