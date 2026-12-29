package com.heytesla.app.speech.product

import com.heytesla.app.speech.SpeechCommandParser
import com.heytesla.app.speech.SpeechCommandPhraseSet
import com.heytesla.app.vehicle.frunk.FrunkVoicePolicy
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject

internal fun interface LiveTransport {
    fun open(key: OpenAiKey, listener: WebSocketListener): WebSocket
}

internal object OpenAiTransport : LiveTransport {
    private val client by lazy {
        OkHttpClient.Builder().connectTimeout(ProductTranscription.CONNECT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(2, TimeUnit.SECONDS).retryOnConnectionFailure(false)
            .followRedirects(false).followSslRedirects(false).build()
    }

    override fun open(key: OpenAiKey, listener: WebSocketListener): WebSocket {
        val request = Request.Builder().url("wss://api.openai.com/v1/realtime?intent=transcription")
            .header("Authorization", key.authorization()).build()
        return client.newWebSocket(request, listener)
    }
}

/** 한 발화당 소켓 하나. 부분 전사·상관 불명 결과는 반환하지 않는다. */
internal class LiveTranscription(
    private val phrases: SpeechCommandPhraseSet,
    private val stopped: () -> Boolean,
    private val now: () -> Long,
    private val onEarlyFailure: () -> Unit,
) : WebSocketListener() {
    private val ready = CompletableDeferred<Boolean>()
    private val finished = CompletableDeferred<Unit>()
    class Final(val text: String?, val receivedAt: Long, val redactedCancellation: Boolean) {
        override fun toString() = "Final(REDACTED)"
    }
    private var result: Final? = null
    private val cleared = CompletableDeferred<Unit>()
    private var socket: WebSocket? = null
    private var configured = false
    private var readyBy = 0L
    private var committed = false
    private var fullGuardedAudio = false
    private var item: String? = null
    private var closed = false
    private var clearing = false
    private var sent = 0
    @Volatile var failure: VoiceFallback? = null
        private set

    @Synchronized fun startWindow(connectMs: Long) {
        readyBy = now() + connectMs
    }

    @Synchronized fun connectionExpired() {
        if (!configured) fail(VoiceFallback.CONNECT_TIMEOUT)
    }

    @Synchronized fun preparing(): Boolean {
        if (!closed && !configured && now() >= readyBy) connectionExpired()
        return !closed && !stopped()
    }

    fun connect(transport: LiveTransport, key: OpenAiKey) {
        if (!preparing()) return
        // 초기 OkHttp 생성·open이 지연되어도 타이머와 OFF가 소켓 잠금을 기다리지 않는다.
        val opened = transport.open(key, this)
        synchronized(this) {
            if (closed || stopped()) opened.cancel() else socket = opened
        }
    }

    suspend fun awaitReady() = ready.await()
    suspend fun awaitFinal() = finished.await()

    /** timeout 경합에서도 이미 수신한 부정 결과를 소켓 정리 지연 때문에 잃지 않는다. */
    @Synchronized fun finish(): Final? {
        close()
        return result.also { result = null }
    }

    @Synchronized override fun onOpen(webSocket: WebSocket, response: Response) {
        if (!preparing()) { webSocket.cancel(); return }
        socket = webSocket
        val keywords = listOf("프렁크", "트렁크") + phrases.displayWakeWord.split(' ').filter(String::isNotEmpty)
        val transcription = JSONObject().put("model", MODEL).put("languages", JSONArray().put("ko"))
            .put("keywords", JSONArray(keywords.distinct())).put("delay", "low")
        val input = JSONObject().put("format", JSONObject().put("type", "audio/pcm").put("rate", 24000))
            .put("turn_detection", JSONObject.NULL).put("transcription", transcription)
        val update = JSONObject().put("type", "transcription").put("audio", JSONObject().put("input", input))
        send(JSONObject().put("type", "session.update").put("session", update).toString())
    }

    @Synchronized override fun onMessage(webSocket: WebSocket, text: String) {
        if (closed || stopped() || socket !== webSocket) return
        try {
            if (text.length > 65_536) return fail(VoiceFallback.ERROR)
            val event = JSONObject(text)
            when (event.getString("type")) {
                "session.updated" -> {
                    if (!preparing()) return
                    val session = event.getJSONObject("session")
                    val input = session.getJSONObject("audio").getJSONObject("input")
                    val config = input.getJSONObject("transcription")
                    val format = input.getJSONObject("format")
                    if (configured || session.optString("type") != "transcription" ||
                        config.optString("model") != MODEL || !input.has("turn_detection") || !input.isNull("turn_detection") ||
                        format.optString("type") != "audio/pcm" || format.optInt("rate") != 24000) {
                        return fail(VoiceFallback.ERROR)
                    }
                    configured = true
                    ready.complete(true)
                }
                "input_audio_buffer.cleared" -> if (clearing) cleared.complete(Unit) else fail(VoiceFallback.ERROR)
                "input_audio_buffer.committed" -> {
                    val id = event.opt("item_id") as? String
                    if (!committed || item != null || id.isNullOrBlank()) return fail(VoiceFallback.ERROR)
                    item = id
                }
                "conversation.item.input_audio_transcription.completed" -> {
                    if (!committed || item == null || event.opt("item_id") != item) return fail(VoiceFallback.ERROR)
                    val transcript = event.opt("transcript") as? String
                    if (result != null) return
                    if (transcript == null) return fail(VoiceFallback.ERROR)
                    if (transcript.isBlank() && !fullGuardedAudio) return fail(VoiceFallback.EMPTY)
                    val safe = transcript.takeUnless { it.length > 4096 || it.contains("sk-", ignoreCase = true) }
                    result = Final(safe, now(), safe == null &&
                        FrunkVoicePolicy.containsCancellation(SpeechCommandParser.normalize(transcript)))
                    finished.complete(Unit)
                }
                "error", "conversation.item.input_audio_transcription.failed" -> fail(VoiceFallback.ERROR)
            }
        } catch (_: org.json.JSONException) { fail(VoiceFallback.ERROR) }
    }

    @Synchronized override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        fail(when {
            response?.code == 401 || response?.code == 403 -> VoiceFallback.AUTH
            t is java.net.SocketTimeoutException && committed -> VoiceFallback.FINAL_TIMEOUT
            t is java.net.SocketTimeoutException && !configured -> VoiceFallback.CONNECT_TIMEOUT
            else -> VoiceFallback.CONNECT_FAILED
        })
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = fail(VoiceFallback.CONNECT_FAILED)
    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = fail(VoiceFallback.CONNECT_FAILED)

    private fun inWindow(buffer: ProductUtteranceBuffer): Boolean {
        val onset = buffer.startedAt ?: return false
        return !closed && !stopped() && now() - onset in 0 until FrunkVoicePolicy.COMMAND_MS
    }

    /** 녹음 중에는 endpoint까지만 보낸다. 가드 거절 시 동기 commit에서만 후행분을 이어 보낸다. */
    @Synchronized fun append(buffer: ProductUtteranceBuffer, flush: Boolean = false) {
        if (!configured || closed || committed || clearing || stopped()) return
        val pcm = buffer.pcm ?: return
        val end = buffer.bytes
        while (sent < end && inWindow(buffer)) {
            // 80ms 단위. 다음 표본 한 개를 보류해 청크 경계에서도 선형 보간을 이어간다.
            if (!flush && end - sent < CHUNK + 2) return
            val count = minOf(CHUNK, end - sent)
            val converted = resample(pcm, sent, count, end)
            val encoded = try { Base64.getEncoder().encodeToString(converted) } finally { converted.fill(0) }
            if (!inWindow(buffer) || !send("{\"type\":\"input_audio_buffer.append\",\"audio\":\"$encoded\"}")) return
            sent += count
        }
    }

    @Synchronized fun commit(buffer: ProductUtteranceBuffer): Boolean {
        val guarded = buffer.status == ProductUtteranceBuffer.Status.REJECTED && buffer.guardReason != null
        check((guarded || buffer.status == ProductUtteranceBuffer.Status.COMPLETE) && buffer.pcm != null)
        if (!configured || closed || stopped() || committed || clearing) return false
        append(buffer, flush = true)
        if (sent != buffer.bytes || sent == 0 || !inWindow(buffer)) return false
        fullGuardedAudio = guarded
        committed = true
        return send("{\"type\":\"input_audio_buffer.commit\"}")
    }

    private fun send(message: String): Boolean {
        if (closed || stopped()) return false
        if (socket?.send(message) == true) return true
        fail(VoiceFallback.CONNECT_FAILED)
        return false
    }

    suspend fun discard() {
        val requested = synchronized(this) {
            if (!configured || closed || committed || stopped()) false else {
                clearing = true
                send("{\"type\":\"input_audio_buffer.clear\"}")
            }
        }
        // clear ACK가 없어도 소켓을 폐기한다. 다른 발화에서 세션을 재사용하지 않는다.
        if (requested) withTimeoutOrNull(200L) { cleared.await() }
        close()
    }

    @Synchronized fun fail(reason: VoiceFallback) {
        if (closed) return
        failure = reason
        // 마이크·소켓 callback에서는 JNI를 기다리지 않는다. commit 이후에는 decode가 직접 준비한다.
        if (!clearing && !committed && !stopped()) onEarlyFailure()
        close()
    }

    @Synchronized fun close() {
        if (closed) return
        closed = true
        socket?.cancel()
        socket = null
        ready.complete(false)
        finished.complete(Unit)
        cleared.complete(Unit)
    }

    companion object {
        const val MODEL = "gpt-live-transcribe"
        private const val CHUNK = 2560

        internal fun resample(pcm: ByteArray, offset: Int, count: Int, end: Int): ByteArray {
            require(count % 4 == 0 && offset + count <= end && end <= pcm.size)
            val output = ByteArray(count * 3 / 2)
            var j = 0
            fun put(value: Int) {
                output[j++] = value.toByte()
                output[j++] = (value shr 8).toByte()
            }
            for (i in offset until offset + count step 4) {
                val a = ProductUtteranceBuffer.sample(pcm, i)
                val b = ProductUtteranceBuffer.sample(pcm, i + 2)
                val c = if (i + 4 < end) ProductUtteranceBuffer.sample(pcm, i + 4) else b
                put(a); put((a + 2 * b) / 3); put((2 * b + c) / 3)
            }
            return output
        }
    }
}
