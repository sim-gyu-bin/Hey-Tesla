package com.heytesla.app.speech.product

import com.heytesla.app.speech.KoreanSpeechFailure
import com.heytesla.app.speech.KoreanSpeechStreamResult
import com.heytesla.app.speech.SpeechCommandPhraseSet
import com.heytesla.app.speech.SpeechCommandPhrases
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 실제 전사 라우터와 프로토콜을 구동한다. 네트워크·차량·마이크에 접근하지 않는다. */
internal class SyntheticLiveSocket(
    val reply: String = SpeechCommandPhrases.displaySentence,
    val mode: String = "live",
) : WebSocket, LiveTransport {
    private lateinit var events: WebSocketListener
    val opened = CompletableDeferred<Unit>()
    var connections = 0
    var canceled = false
    var commits = 0
    var clears = 0
    var config: JSONObject? = null
    val audio = ByteArrayOutputStream()
    override fun request() = Request.Builder().url("https://example.invalid/").build()
    override fun queueSize() = 0L
    var onCancel: () -> Unit = {}
    var onAppend: () -> Unit = {}
    val committed = CompletableDeferred<Unit>()
    override fun cancel() { canceled = true; onCancel() }
    override fun close(code: Int, reason: String?) = true
    override fun send(bytes: ByteString): Boolean = error("binary input not allowed")
    override fun open(key: OpenAiKey, listener: WebSocketListener): WebSocket {
        connections++
        events = listener
        val response = Response.Builder().request(request()).protocol(Protocol.HTTP_1_1)
            .code(mode.toIntOrNull() ?: 101).message("synthetic").build()
        when (mode) {
            "connect-timeout", "not-ready" -> Unit
            "socket-timeout" -> listener.onFailure(this, java.net.SocketTimeoutException(), null)
            "disconnect", "401", "403", "503" -> listener.onFailure(this, IOException("private"), response)
            else -> listener.onOpen(this, response)
        }
        opened.complete(Unit)
        return this
    }
    fun finishHandshake() {
        events.onOpen(this, Response.Builder().request(request()).protocol(Protocol.HTTP_1_1)
            .code(101).message("synthetic").build())
    }
    private fun event(type: String, body: JSONObject = JSONObject()) =
        events.onMessage(this, body.put("type", type).toString())
    fun completed(id: String = "turn") = event("conversation.item.input_audio_transcription.completed",
        JSONObject().put("item_id", id).put("transcript", reply))
    override fun send(text: String): Boolean {
        val message = JSONObject(text)
        when (message.getString("type")) {
            "session.update" -> {
                val session = message.getJSONObject("session")
                config = session.getJSONObject("audio").getJSONObject("input")
                event("session.updated", JSONObject().put("session", session))
            }
            "input_audio_buffer.append" -> {
                audio.write(Base64.getDecoder().decode(message.getString("audio")))
                onAppend()
                if (mode == "drop") events.onFailure(this, IOException(), null)
            }
            "input_audio_buffer.clear" -> { clears++; event("input_audio_buffer.cleared") }
            "input_audio_buffer.commit" -> {
                commits++
                event("input_audio_buffer.committed", JSONObject().put("item_id", "turn"))
                committed.complete(Unit)
                when (mode) {
                    "timeout", "manual" -> Unit
                    "final-socket-timeout" -> events.onFailure(this, java.net.SocketTimeoutException(), null)
                    "final-drop" -> events.onFailure(this, IOException(), null)
                    "error" -> event("error")
                    "wrong-id" -> completed("previous")
                    else -> completed()
                }
            }
        }
        return true
    }
}

internal class SyntheticVoiceTurn(
    val socket: SyntheticLiveSocket = SyntheticLiveSocket(),
    phrases: SpeechCommandPhraseSet = SpeechCommandPhrases,
    @Volatile var stopped: Boolean = false,
    private val models: ProductVoiceModels? = null,
    private val speechAtEnd: Boolean = false,
) : ProductVad {
    private var primary = 0
    private var secondary = 0
    var elapsed = 2200L
    var checks = 0
    var localCalls = 0
    private lateinit var leaseScope: CoroutineScope
    val preparationFailure = CompletableDeferred<KoreanSpeechFailure>()
    private val setupFailed = CompletableDeferred<Unit>()
    val route = ProductTranscription(phrases, {
        when (socket.mode) {
            "no-key" -> null
            "corrupt" -> throw IOException()
            else -> OpenAiKey.parse("sk-" + "z".repeat(44))
        }
    }, { checks++; socket.mode != "offline" }, { elapsed }, { stopped },
        onEarlyFailure = {
            setupFailed.complete(Unit)
            models?.warmLocal(leaseScope, { stopped }) { failure ->
                stopped = true
                preparationFailure.complete(failure)
            }
        }, transport = socket,
        connectMs = if (socket.mode == "connect-timeout") 30 else 2_000,
        finalMs = if (socket.mode == "timeout") 30 else 2_500)
    val buffer = ProductUtteranceBuffer(models ?: this)
    private val pcm = ByteArray(2112 * 32)
    override fun reset() { primary = 0; secondary = 0 }
    override fun primary(window: FloatArray) = when (++primary) {
        50 -> ProductVad.State.END
        in 4..49 -> ProductVad.State.SPEECH
        else -> ProductVad.State.QUIET
    }
    private var guard: ProductVoiceGuardReason? = null
    override fun secondary(window: FloatArray): Boolean {
        secondary++
        if (speechAtEnd && secondary >= 31) return true
        return when (guard) {
            ProductVoiceGuardReason.SECONDARY_NO_SPEECH -> false
            ProductVoiceGuardReason.SECONDARY_MULTIPLE_REGIONS -> secondary in 5..12 || secondary in 19..24
            else -> secondary in 5..24
        }
    }

    suspend fun beforeStart(scope: CoroutineScope, signal: suspend () -> Boolean): Boolean {
        leaseScope = scope
        return route.beforeStart(scope, signal)
    }

    suspend fun capture(scope: CoroutineScope, flag: ProductVoiceGuardReason? = null) {
        check(beforeStart(scope) { true })
        withTimeout(4000) {
            if (socket.mode in listOf("no-key", "offline", "corrupt")) setupFailed.await()
            else socket.opened.await()
        }
        feed(flag)
    }

    fun feed(flag: ProductVoiceGuardReason? = null) {
        guard = flag
        for (i in 100 * 32 until 960 * 32 step 2) {
            if (flag == ProductVoiceGuardReason.INTERNAL_GAP && i in 400 * 32 until 680 * 32) continue
            pcm[i] = 1; pcm[i+1] = 10
        }
        val tailMs = when (flag) {
            ProductVoiceGuardReason.TRAILING_RELATIVE_LEVEL -> 80
            ProductVoiceGuardReason.TRAILING_ABSOLUTE_LEVEL -> 20
            else -> 0
        }
        for (i in 1660 * 32 until (1660 + tailMs) * 32 step 2) pcm[i + 1] = 10
        if (flag != null) pcm[pcm.lastIndex - 1] = 71
        for (offset in pcm.indices step 640) {
            val count = minOf(640, pcm.size - offset)
            buffer.append(pcm, count, (offset + count) / 32L, offset)
            route.append(buffer)
        }
        check(socket.commits == 0)
    }

    suspend fun review() = route.review(buffer, models ?: this)

    fun fullAudioMatches() = socket.audio.toByteArray().contentEquals(
        LiveTranscription.resample(pcm, 0, pcm.size, pcm.size))

    suspend fun decode(): KoreanSpeechStreamResult {
        val original = buffer.pcm
        return route.decode(buffer, models ?: this) { input, canceled ->
            check(!canceled() && input === buffer && input.pcm === original && input.bytes == 1600 * 32)
            check(pcm.copyOf(input.bytes).contentEquals(requireNotNull(input.pcm).copyOf(input.bytes)))
            localCalls++
            models?.decode(input, canceled) ?:
                KoreanSpeechStreamResult(SpeechCommandPhrases.displaySentence, null, 1, 1, input.bytes, true, true, false)
        }
    }
}

class ProductTranscriptionTest {
    @Test fun blockedKeyLookupCannotDelayLocalWarmupOrOpenALateSocket() = runBlocking {
        val socket = SyntheticLiveSocket()
        val entered = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        val warm = CompletableDeferred<Unit>()
        val route = ProductTranscription(SpeechCommandPhrases, {
            entered.complete(Unit)
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            OpenAiKey.parse("sk-" + "z".repeat(44))
        }, { true }, { 0L }, { false }, { warm.complete(Unit) }, socket, connectMs = 500L)
        try {
            assertTrue(route.beforeStart(this) { true })
            withTimeout(4000) { entered.await(); warm.await() }
            assertEquals(0, socket.connections)
        } finally {
            release.countDown()
            route.close()
        }
        assertEquals(0, socket.connections)
    }

    @Test fun handshakeRunsDuringHapticAndReadinessLossClosesWithoutAudio() = runBlocking {
        val turn = SyntheticVoiceTurn()
        var enabled = true
        var canceled = false
        val haptics = ProductVoiceHaptics({ true }, object : ProductVoiceHaptics.Driver {
            override fun play(signal: ProductVoiceHaptics.Signal) = true
            override fun cancel() { canceled = true }
        })
        val canRecord = turn.beforeStart(this) {
            haptics.beforeRecording(false, { enabled }) {
                withTimeout(4000) { turn.socket.opened.await() }
                assertNotNull(turn.socket.config)
                enabled = false
                turn.stopped = true
            }
        }
        assertFalse(canRecord)
        assertTrue(canceled && turn.socket.canceled)
        assertEquals(0, turn.socket.audio.size())
        assertEquals(0, turn.socket.commits)
        turn.route.close()
    }

    @Test fun absentCorruptAndOfflineNeverOpenSocket() = runBlocking {
        for ((mode,reason) in mapOf("no-key" to VoiceFallback.NO_KEY, "corrupt" to VoiceFallback.KEY_ERROR,
            "offline" to VoiceFallback.OFFLINE)) {
            val t = SyntheticVoiceTurn(SyntheticLiveSocket(mode = mode))
            t.capture(this); assertTrue(t.buffer.verify()); t.decode()
            assertEquals(0, t.socket.connections)
            assertEquals(if (mode == "offline") 1 else 0, t.checks)
            assertEquals(reason, t.route.fallback); assertEquals(1, t.localCalls)
        }
    }

    @Test fun readyStreamsOnlyDetectedSliceAndCommitsOnceAfterGuard() = runBlocking {
        for (wake in listOf("", "안녕 자동차")) {
            val phrases = SpeechCommandPhrases.copy(displayWakeWord = wake)
            val t = SyntheticVoiceTurn(SyntheticLiveSocket(phrases.displaySentence), phrases)
            t.capture(this)
            val input = checkNotNull(t.socket.config)
            assertTrue(input.isNull("turn_detection"))
            assertEquals(24000, input.getJSONObject("format").getInt("rate"))
            val config = input.getJSONObject("transcription")
            assertEquals("ko", config.getJSONArray("languages").getString(0))
            assertEquals("low", config.getString("delay"))
            val keywords = config.getJSONArray("keywords")
            assertEquals(if (wake.isEmpty()) 2 else 4, keywords.length())
            assertEquals("프렁크", keywords.getString(0)); assertEquals("트렁크", keywords.getString(1))
            if (wake.isNotEmpty()) assertEquals("자동차", keywords.getString(3))
            assertTrue(t.socket.audio.size() > 0); assertEquals(0, t.socket.commits)
            assertTrue(t.buffer.verify()); val result = t.decode()
            assertEquals(phrases.displaySentence, result.text); assertFalse(result.toString().contains(phrases.displaySentence))
            assertEquals(VoiceEngine.OPENAI_LIVE, t.route.engine); assertNull(t.route.fallback)
            assertEquals(0, t.localCalls); assertEquals(1, t.socket.commits); assertTrue(t.socket.canceled)
            val pcm = checkNotNull(t.buffer.pcm)
            assertArrayEquals(LiveTranscription.resample(pcm, 0, t.buffer.bytes, t.buffer.bytes), t.socket.audio.toByteArray())
            assertEquals(1600 * 48, t.socket.audio.size())
        }
    }

    @Test fun failuresTimeoutAndMismatchedItemsFallbackOnceToIdenticalPcm() = runBlocking {
        for ((mode, reason) in mapOf("401" to VoiceFallback.AUTH, "403" to VoiceFallback.AUTH,
            "503" to VoiceFallback.CONNECT_FAILED, "disconnect" to VoiceFallback.CONNECT_FAILED,
            "drop" to VoiceFallback.CONNECT_FAILED, "timeout" to VoiceFallback.FINAL_TIMEOUT,
            "socket-timeout" to VoiceFallback.CONNECT_TIMEOUT, "final-socket-timeout" to VoiceFallback.FINAL_TIMEOUT,
            "connect-timeout" to VoiceFallback.CONNECT_TIMEOUT, "empty" to VoiceFallback.EMPTY,
            "wrong-id" to VoiceFallback.ERROR, "error" to VoiceFallback.ERROR)) {
            val t = SyntheticVoiceTurn(SyntheticLiveSocket(if (mode == "empty") " " else "프렁크 열어줘", mode))
            t.capture(this); assertEquals(ProductTranscription.Review.Verified, t.review()); val result = t.decode()
            assertEquals(mode, reason, t.route.fallback); assertTrue(t.socket.canceled)
            assertEquals(1, t.localCalls); assertEquals(VoiceEngine.ZIPFORMER, t.route.engine)
            assertTrue(result.decodeCompleted); assertEquals(t.buffer.bytes, result.consumedBytes)
            t.socket.completed(); assertEquals(VoiceEngine.ZIPFORMER, t.route.engine)
        }
    }

    @Test fun guardedLiveFlushesEverySampleAndWipesBeforeWaitingForFinal() = runBlocking {
        for (flag in ProductVoiceGuardReason.entries - ProductVoiceGuardReason.TAIL_OBSERVATION_INCOMPLETE) {
            for (reply in listOf("프렁크 열어줘", "프렁크 열어줘 아니", "취소", "트렁크 열어줘", "")) {
                val t = SyntheticVoiceTurn(SyntheticLiveSocket(reply))
                t.capture(this, flag)
                val original = checkNotNull(t.buffer.pcm)
                assertTrue(t.socket.audio.size() in 1 until 1600 * 48)
                val review = t.review() as ProductTranscription.Review.FullAudio
                assertEquals(reply, review.result.text)
                assertEquals(flag, t.buffer.guardReason)
                assertEquals(2112 * 32, review.result.consumedBytes)
                assertTrue(t.fullAudioMatches())
                assertEquals(1, t.socket.commits)
                assertFalse(t.buffer.verifiedBy(t))
                assertNull(t.buffer.pcm)
                assertTrue(original.all { it == 0.toByte() })
                assertTrue(runCatching { t.decode() }.exceptionOrNull() is IllegalStateException)
                assertEquals(0, t.localCalls)
            }
        }
    }

    @Test fun callAndSilencingResumeOnlyInNormalMode() = runBlocking {
        val modes = listOf(2, 3, 0).iterator()
        val waits = mutableListOf<Long>()
        assertTrue(awaitAudioReady(ProductVoiceSession.SILENCED, { true }, { modes.next() }) { waits.add(it) })
        assertEquals(listOf(1000L, 500L, 500L), waits)
        var active = true
        assertFalse(awaitAudioReady(null, { active }, { 2 }) { active = false })
    }

    @Test fun quietCompleteGuardUsesWholePcmOnceOnConnectionFailure() = runBlocking {
        for (mode in listOf("socket-timeout", "offline", "no-key", "not-ready", "drop", "final-drop", "401")) {
            for (flag in listOf(ProductVoiceGuardReason.INTERNAL_GAP, ProductVoiceGuardReason.TRAILING_RELATIVE_LEVEL,
                ProductVoiceGuardReason.TRAILING_ABSOLUTE_LEVEL)) {
                val t = SyntheticVoiceTurn(SyntheticLiveSocket(mode = mode))
                t.capture(this, flag)
                val original = checkNotNull(t.buffer.pcm)
                var calls = 0
                val result = t.route.review(t.buffer, t) { input, canceled ->
                    calls++
                    assertTrue(input.allowsBackup(t))
                    assertFalse(canceled())
                    assertEquals(2112 * 32, input.bytes)
                    KoreanSpeechStreamResult(SpeechCommandPhrases.displaySentence, null, 1, 1, input.bytes, true, true, false)
                }
                val eligible = mode != "401" && flag != ProductVoiceGuardReason.TRAILING_ABSOLUTE_LEVEL
                assertEquals(mode, if (eligible) 1 else 0, calls)
                if (eligible) {
                    assertEquals(VoiceEngine.ZIPFORMER, t.route.engine)
                    assertEquals(SpeechCommandPhrases.displaySentence, (result as ProductTranscription.Review.FullAudio).result.text)
                    if (mode == "socket-timeout") assertEquals(VoiceFallback.CONNECT_TIMEOUT, t.route.fallback)
                } else assertEquals(ProductTranscription.Review.Rejected, result)
                assertNull(t.buffer.pcm)
                assertTrue(original.all { it == 0.toByte() })
                t.route.close()
            }
        }
    }

    @Test fun failingBackupWipesAudioAndNeverReopensTheWindow() = runBlocking {
        val t = SyntheticVoiceTurn(SyntheticLiveSocket(mode = "offline"))
        t.capture(this, ProductVoiceGuardReason.INTERNAL_GAP)
        val original = checkNotNull(t.buffer.pcm)
        val failure = runCatching { t.route.review(t.buffer, t) { _, _ -> throw IOException() } }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertFalse(t.buffer.allowsBackup(t))
        assertNull(t.buffer.pcm)
        assertTrue(original.all { it == 0.toByte() })
        t.route.close()
    }

    @Test fun shortGuardedTurnWaitsForSessionThenCommitsWholeRecordingOnce() = runBlocking {
        for (expired in listOf(false, true)) {
            val turn = SyntheticVoiceTurn(SyntheticLiveSocket(mode = "not-ready"))
            turn.capture(this, ProductVoiceGuardReason.INTERNAL_GAP)
            val original = checkNotNull(turn.buffer.pcm)
            val pending = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                turn.route.review(turn.buffer, turn) { _, _ -> error("unexpected local decode") }
            }
            assertFalse(pending.isCompleted)
            assertEquals(0, turn.socket.commits)
            if (expired) turn.elapsed = requireNotNull(turn.buffer.startedAt) + 10_000
            turn.socket.finishHandshake()
            val outcome = pending.await()
            if (expired) {
                assertEquals(ProductTranscription.Review.Rejected, outcome)
                assertEquals(0, turn.socket.commits)
            } else {
                assertEquals(VoiceEngine.OPENAI_LIVE, turn.route.engine)
                assertNull(turn.route.fallback)
                assertEquals(1, turn.socket.commits)
                assertTrue(turn.fullAudioMatches())
                assertEquals(SpeechCommandPhrases.displaySentence,
                    (outcome as ProductTranscription.Review.FullAudio).result.text)
            }
            assertTrue(original.all { it == 0.toByte() })
            turn.route.close()
        }
    }

    @Test fun cancellationDuringGuardedHandshakeWipesPcmAndCannotCommit() = runBlocking {
        val turn = SyntheticVoiceTurn(SyntheticLiveSocket(mode = "not-ready"))
        turn.capture(this, ProductVoiceGuardReason.TRAILING_ABSOLUTE_LEVEL)
        val original = checkNotNull(turn.buffer.pcm)
        val pending = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { turn.review() }
        assertFalse(pending.isCompleted)
        turn.stopped = true
        turn.route.abort()
        assertEquals(ProductTranscription.Review.Rejected, pending.await())
        assertTrue(original.all { it == 0.toByte() })
        assertEquals(0, turn.socket.commits)
        turn.route.close()
    }

    @Test fun guardedFailuresWithoutBackupNeverReuseEarlyPcm() = runBlocking {
        for ((mode, reason) in mapOf("offline" to VoiceFallback.OFFLINE, "no-key" to VoiceFallback.NO_KEY,
            "401" to VoiceFallback.AUTH, "not-ready" to VoiceFallback.NOT_READY, "drop" to VoiceFallback.CONNECT_FAILED,
            "timeout" to VoiceFallback.FINAL_TIMEOUT, "wrong-id" to VoiceFallback.ERROR, "error" to VoiceFallback.ERROR)) {
            for (flag in listOf(ProductVoiceGuardReason.INTERNAL_GAP, ProductVoiceGuardReason.TRAILING_ABSOLUTE_LEVEL,
                ProductVoiceGuardReason.TRAILING_RELATIVE_LEVEL)) {
                val t = SyntheticVoiceTurn(SyntheticLiveSocket(mode = mode))
                t.capture(this, flag)
                val original = checkNotNull(t.buffer.pcm)
                assertEquals(ProductTranscription.Review.Rejected, t.review())
                assertEquals(mode, reason, t.route.fallback)
                assertNull(t.route.engine)
                assertEquals(flag, t.buffer.guardReason)
                assertEquals(ProductUtteranceBuffer.Status.REJECTED, t.buffer.status)
                assertNull(t.buffer.pcm)
                assertTrue(original.all { it == 0.toByte() })
                assertTrue(runCatching { t.decode() }.exceptionOrNull() is IllegalStateException)
                assertEquals(0, t.localCalls)
                if (mode in listOf("timeout", "error", "wrong-id")) assertTrue(t.fullAudioMatches())
                else assertEquals(0, t.socket.commits)
            }
        }
    }

    private fun fillTail(turn: SyntheticVoiceTurn, level: Int): ByteArray {
        val pcm = checkNotNull(turn.buffer.pcm)
        for (i in (2112 - 60) * 32 until 2112 * 32 step 2) {
            val sample = if (i % 4 == 0) level else -level
            pcm[i] = sample.toByte()
            pcm[i + 1] = (sample shr 8).toByte()
        }
        return pcm
    }

    @Test fun weakNonSpeechAtEndAllowsOnlyFullLiveAndPreservesNegativeSuffix() = runBlocking {
        for (level in listOf(200, 400, 700, 800, 999)) {
            val reply = if (level == 700) "프렁크 열어줘 아니" else "프렁크 열어줘"
            val turn = SyntheticVoiceTurn(SyntheticLiveSocket(reply))
            turn.capture(this, ProductVoiceGuardReason.INTERNAL_GAP)
            val pcm = fillTail(turn, level)
            val review = turn.review() as ProductTranscription.Review.FullAudio
            assertEquals(reply, review.result.text)
            assertEquals(2112 * 48, turn.socket.audio.size())
            assertEquals(1, turn.socket.commits)
            assertEquals(VoiceEngine.OPENAI_LIVE, turn.route.engine)
            assertNull(turn.route.fallback)
            assertFalse(turn.buffer.verifiedBy(turn))
            assertEquals(0, turn.localCalls)
            assertTrue(pcm.all { it == 0.toByte() })
        }
    }

    @Test fun strongTailOrQuietSpeechCannotBeCommittedOrDecodedLocally() = runBlocking {
        for ((level, speech) in listOf(1000 to false, 500 to true)) {
            val turn = SyntheticVoiceTurn(speechAtEnd = speech)
            turn.capture(this, ProductVoiceGuardReason.INTERNAL_GAP)
            val pcm = fillTail(turn, level)
            assertEquals(ProductTranscription.Review.Rejected, turn.review())
            assertEquals(VoiceFallback.TAIL_ACTIVE, turn.route.fallback)
            assertEquals(0, turn.socket.commits)
            assertEquals(0, turn.localCalls)
            assertTrue(pcm.all { it == 0.toByte() })
        }
    }

    @Test fun tailStillActiveCannotAuthorizeEvenWhenServerWouldReturnExactCommand() = runBlocking {
        val t = SyntheticVoiceTurn()
        t.capture(this, ProductVoiceGuardReason.INTERNAL_GAP)
        val pcm = checkNotNull(t.buffer.pcm)
        for (i in 2092 * 32 until 2112 * 32 step 2) pcm[i + 1] = 12
        assertEquals(ProductTranscription.Review.Rejected, t.review())
        assertEquals(VoiceFallback.TAIL_ACTIVE, t.route.fallback)
        assertEquals(ProductVoiceGuardReason.INTERNAL_GAP, t.buffer.guardReason)
        assertTrue(pcm.all { it == 0.toByte() })
        assertEquals(0, t.socket.commits)
    }

    @Test fun guardedSensitiveCancellationStopsRatherThanRearming() = runBlocking {
        val t = SyntheticVoiceTurn(SyntheticLiveSocket("SK-텔레콤 프렁크 열어줘 취 소"))
        t.capture(this, ProductVoiceGuardReason.TRAILING_RELATIVE_LEVEL)
        assertEquals(ProductTranscription.Review.Canceled, t.review())
        assertNull(t.buffer.pcm)
        assertEquals(0, t.localCalls)
    }

    @Test fun expiryDuringFullFlushStopsRemainingChunksAndCommit() = runBlocking {
        val t = SyntheticVoiceTurn()
        t.capture(this, ProductVoiceGuardReason.INTERNAL_GAP)
        var chunks = 0
        t.socket.onAppend = { chunks++; t.elapsed = requireNotNull(t.buffer.startedAt) + 10_000 }
        assertEquals(ProductTranscription.Review.Rejected, t.review())
        assertEquals(1, chunks)
        assertEquals(0, t.socket.commits)
        assertNull(t.buffer.pcm)
    }

    @Test fun guardedPcmIsAlreadyZeroWhileFinalTranscriptIsOutstanding() = runBlocking {
        val t = SyntheticVoiceTurn(SyntheticLiveSocket(mode = "manual"))
        t.capture(this, ProductVoiceGuardReason.INTERNAL_GAP)
        val pcm = checkNotNull(t.buffer.pcm)
        val pending = async { t.review() }
        withTimeout(2000) { t.socket.committed.await() }
        assertFalse(pending.isCompleted)
        assertTrue(pcm.all { it == 0.toByte() })
        t.stopped = true
        t.route.abort()
        t.socket.completed()
        assertEquals(ProductTranscription.Review.Rejected, pending.await())
        assertEquals(0, t.localCalls)
    }

    @Test fun guardedReviewCannotCommitAfterExpiryOrStop() = runBlocking {
        for (expired in listOf(true, false)) {
            val t = SyntheticVoiceTurn()
            t.capture(this, ProductVoiceGuardReason.INTERNAL_GAP)
            if (expired) t.elapsed = requireNotNull(t.buffer.startedAt) + 10_000 else t.stopped = true
            assertEquals(ProductTranscription.Review.Rejected, t.review())
            assertEquals(0, t.socket.commits)
            assertNull(t.buffer.pcm)
            assertEquals(0, t.localCalls)
        }
    }

    @Test fun negativeArrivingBeforeDeadlineIsNeverRetriedEvenWhenCleanupRunsLate() = runBlocking {
        val t = SyntheticVoiceTurn(SyntheticLiveSocket("프렁크 열지 마"))
        t.socket.onCancel = { t.elapsed += 2600 }
        t.capture(this); assertTrue(t.buffer.verify())
        val result = t.decode()
        assertEquals("프렁크 열지 마", result.text)
        assertEquals(0, t.localCalls); assertEquals(2600L, result.cleanupMs)
    }

    @Test fun sensitiveNegativeIsSealedWithoutRetentionOrLocalRetry() = runBlocking {
        val t = SyntheticVoiceTurn(SyntheticLiveSocket("SK-텔레콤, 프렁크 열지 마"))
        t.capture(this); assertTrue(t.buffer.verify())
        val result = t.decode()
        assertEquals(KoreanSpeechFailure.DECODE_FAILED, result.failure)
        assertNull(result.text); assertEquals(0, t.localCalls)
    }

    @Test fun stoppedOrExpiredTurnNeverCommitsOrFallsBack() = runBlocking {
        for (expired in listOf(true, false)) {
            val t = SyntheticVoiceTurn(); t.capture(this); assertTrue(t.buffer.verify())
            if (expired) t.elapsed = requireNotNull(t.buffer.startedAt) + 10_000L else { t.stopped = true; t.route.abort() }
            assertEquals(KoreanSpeechFailure.CANCELED, t.decode().failure)
            assertEquals(0, t.socket.commits); assertEquals(0, t.localCalls); assertTrue(t.socket.canceled)
        }
    }
}
