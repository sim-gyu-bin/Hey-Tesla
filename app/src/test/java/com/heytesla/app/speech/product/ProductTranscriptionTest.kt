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
    override fun cancel() { canceled = true; onCancel() }
    override fun close(code: Int, reason: String?) = true
    override fun send(bytes: ByteString): Boolean = error("binary input not allowed")
    override fun open(key: OpenAiKey, listener: WebSocketListener): WebSocket {
        connections++
        events = listener
        val response = Response.Builder().request(request()).protocol(Protocol.HTTP_1_1)
            .code(mode.toIntOrNull() ?: 101).message("synthetic").build()
        when (mode) {
            "connect-timeout" -> Unit
            "socket-timeout" -> listener.onFailure(this, java.net.SocketTimeoutException(), null)
            "disconnect", "401", "403", "503" -> listener.onFailure(this, IOException("private"), response)
            else -> listener.onOpen(this, response)
        }
        opened.complete(Unit)
        return this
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
                if (mode == "drop") events.onFailure(this, IOException(), null)
            }
            "input_audio_buffer.clear" -> { clears++; event("input_audio_buffer.cleared") }
            "input_audio_buffer.commit" -> {
                commits++
                event("input_audio_buffer.committed", JSONObject().put("item_id", "turn"))
                when (mode) {
                    "timeout" -> Unit
                    "final-socket-timeout" -> events.onFailure(this, java.net.SocketTimeoutException(), null)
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
) : ProductVad {
    private var primary = 0
    private var secondary = 0
    var elapsed = 2200L
    var checks = 0
    var localCalls = 0
    private lateinit var leaseScope: CoroutineScope
    val preparationFailure = CompletableDeferred<KoreanSpeechFailure>()
    val route = ProductTranscription(phrases, {
        when (socket.mode) {
            "no-key" -> null
            "corrupt" -> throw IOException()
            else -> OpenAiKey.parse("sk-" + "z".repeat(44))
        }
    }, { checks++; socket.mode != "offline" }, { elapsed }, { stopped },
        onEarlyFailure = {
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
    override fun secondary(window: FloatArray) = ++secondary in 5..24

    suspend fun beforeStart(scope: CoroutineScope, signal: suspend () -> Boolean): Boolean {
        leaseScope = scope
        return route.beforeStart(scope, signal)
    }

    suspend fun capture(scope: CoroutineScope, gap: Boolean = false) {
        check(beforeStart(scope) { true })
        if (socket.mode !in listOf("no-key", "offline", "corrupt")) withTimeout(4000) { socket.opened.await() }
        feed(gap)
    }

    fun feed(gap: Boolean = false) {
        for (i in 100 * 32 until 960 * 32 step 2) {
            if (gap && i in 400 * 32 until 680 * 32) continue
            pcm[i] = 1; pcm[i+1] = 10
        }
        for (offset in pcm.indices step 640) {
            val count = minOf(640, pcm.size - offset)
            buffer.append(pcm, count, (offset + count) / 32L, offset)
            route.append(buffer)
        }
        check(socket.commits == 0)
    }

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
            t.capture(this); assertTrue(t.buffer.verify()); val result = t.decode()
            assertEquals(mode, reason, t.route.fallback); assertTrue(t.socket.canceled)
            assertEquals(1, t.localCalls); assertEquals(VoiceEngine.ZIPFORMER, t.route.engine)
            assertTrue(result.decodeCompleted); assertEquals(t.buffer.bytes, result.consumedBytes)
            t.socket.completed(); assertEquals(VoiceEngine.ZIPFORMER, t.route.engine)
        }
    }

    @Test fun rejectedGuardClearsWithoutCommitOrLocalDecode() = runBlocking {
        val t = SyntheticVoiceTurn(); t.capture(this, gap = true)
        assertTrue(t.socket.audio.size() > 0); val original = checkNotNull(t.buffer.pcm)
        assertFalse(t.buffer.verify()); t.route.discard()
        assertEquals(ProductVoiceGuardReason.INTERNAL_GAP, t.buffer.guardReason)
        assertTrue(original.all { it == 0.toByte() }); assertEquals(1, t.socket.clears)
        assertEquals(0, t.socket.commits); assertEquals(0, t.localCalls); assertTrue(t.socket.canceled)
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
