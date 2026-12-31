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
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

enum class GeminiStatus {
    GEMINI_READY, GEMINI_AUTH, GEMINI_SETUP_FAILED, GEMINI_TIMEOUT, GEMINI_CLOSED, GEMINI_OFFLINE, GEMINI_KEY_ERROR
}

internal fun interface GeminiTransport {
    fun open(request: Request, listener: WebSocketListener): WebSocket
}

private object GoogleLive : GeminiTransport {
    private val client = OkHttpClient.Builder().connectTimeout(3500, TimeUnit.MILLISECONDS)
        .pingInterval(5, TimeUnit.SECONDS).retryOnConnectionFailure(false)
        .followRedirects(false).followSslRedirects(false).build()
    override fun open(request: Request, listener: WebSocketListener) = client.newWebSocket(request, listener)
}

/** 통화로 중단되기 전까지 한 소켓. 명령과 일치하는 접두사만 기억하고 잡담은 보관하지 않는다. */
internal class GeminiLiveStream(
    private val phrases: SpeechCommandPhraseSet,
    private val now: () -> Long,
    private val transport: GeminiTransport = GoogleLive,
) : WebSocketListener(), AutoCloseable {
    private val setup = CompletableDeferred<Boolean>()
    private var socket: WebSocket? = null
    private var closed = false
    private var ready = false
    private val pcm = ByteArray(3200)
    private var filled = 0
    private var started: Long? = null
    private var lastText = 0L
    private var prefix: String? = ""
    private var sentAudio = false
    private var interim = false
    private var complete = false
    private var pendingSince: Long? = null
    @Volatile var failure: GeminiStatus? = null
        private set
    var confirmedText: String? = null
        private set
    @Volatile var commandStartedAt: Long? = null
        private set

    suspend fun connect(read: () -> GeminiKey?, online: () -> Boolean): Boolean {
        if (!networkReady(online)) return false
        val key = try { read() } catch (_: Exception) { null } ?: return fail(GeminiStatus.GEMINI_KEY_ERROR)
        val request = key.authorize(Request.Builder().url(ENDPOINT)).build()
        try {
            synchronized(this) {
                if (closed) return false
                val opened = transport.open(request, this)
                if (closed) opened.cancel() else socket = opened
            }
        } catch (_: Exception) { return fail(GeminiStatus.GEMINI_SETUP_FAILED) }
        return withTimeoutOrNull(3500L) { setup.await() } ?: fail(GeminiStatus.GEMINI_TIMEOUT)
    }

    @Synchronized override fun onOpen(webSocket: WebSocket, response: Response) {
        if (closed) return
        val words = linkedSetOf("프렁크", "트렁크", "테슬라", "충전구")
        words.addAll(phrases.displayWakeWord.split(' ').filter(String::isNotBlank))
        val config = JSONObject().put("model", "models/gemini-transcribe-live-1")
            .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("TEXT")))
            .put("inputAudioTranscription", JSONObject().put("languageCodes", JSONArray().put("ko-KR"))
                .put("customVocabulary", JSONArray(words)))
            .put("realtimeInputConfig", JSONObject().put("automaticActivityDetection", JSONObject()
                .put("disabled", false).put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                .put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                .put("prefixPaddingMs", 300).put("silenceDurationMs", 300)))
        if (!webSocket.send(JSONObject().put("setup", config).toString())) fail(GeminiStatus.GEMINI_SETUP_FAILED)
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onMessage(webSocket, bytes.utf8())

    @Synchronized override fun onMessage(webSocket: WebSocket, text: String) {
        if (closed || commandStartedAt != null) return
        val message = try { JSONObject(text) } catch (_: Exception) { fail(GeminiStatus.GEMINI_CLOSED); return }
        if (message.has("error") || message.has("goAway")) {
            fail(when (message.optJSONObject("error")?.optInt("code")) {
                401, 403 -> GeminiStatus.GEMINI_AUTH
                else -> if (ready) GeminiStatus.GEMINI_CLOSED else GeminiStatus.GEMINI_SETUP_FAILED
            })
            return
        }
        if (message.optJSONObject("setupComplete") != null) {
            ready = true
            setup.complete(true)
        }
        if (!ready || !sentAudio) return
        val content = message.optJSONObject("serverContent")
        if (content?.optBoolean("interrupted") == true) { reset(); return }
        val activity = message.optJSONObject("voiceActivity")?.optString("type")
        // 다음 발화의 전사가 늦게 도착해도 시작 신호만으로 유예 중인 명령을 취소한다.
        if (activity == "ACTIVITY_START" && (complete || pendingSince != null)) reset()
        val at = now()
        val input = content?.optJSONObject("inputTranscription")
        val partial = content?.has("interimInputTranscription") == true || input?.opt("finished") == false
        if (input != null || partial) {
            if (complete || at - lastText >= SILENCE_MS) reset()
            if (started == null) started = at
            lastText = at
            interim = partial
            val fragment = input?.opt("text") as? String
            if (!partial) {
                prefix = prefix?.let { previous ->
                    if (fragment == null || fragment.length > SpeechCommandParser.MAX_NORMALIZED_LENGTH) null
                    else (previous + SpeechCommandParser.normalize(fragment)).takeIf(phrases.normalizedSentence::startsWith)
                }
            }
        }
        // 같은 턴의 generationComplete와 ACTIVITY_END가 따로 와도 첫 완료 시각을 유지한다.
        val ended = content?.optBoolean("turnComplete") == true ||
            content?.optBoolean("generationComplete") == true || activity == "ACTIVITY_END"
        if (ended && !complete && started != null) {
            complete = true
            pendingSince = at
        }
    }

    private fun reset() {
        started = null; prefix = ""; interim = false; complete = false; pendingSince = null
    }

    fun networkReady(online: () -> Boolean): Boolean {
        val available = try { online() } catch (_: Exception) { false }
        return available || fail(GeminiStatus.GEMINI_OFFLINE)
    }

    /** AudioRecord 스레드에서 호출한다. true면 캡처를 종료하고 반드시 해제한 뒤에만 판정한다. */
    @Synchronized fun consume(chunk: ByteArray, count: Int, at: Long): Boolean {
        if (closed) return true
        if (!ready) return false
        var offset = 0
        while (offset < count) {
            val n = minOf(pcm.size - filled, count - offset)
            chunk.copyInto(pcm, filled, offset, offset + n)
            filled += n; offset += n
            if (filled == pcm.size) {
                val ws = socket
                val sent = try {
                    ws != null && ws.queueSize() < 64_000 && ws.send(
                        """{"realtimeInput":{"mediaChunks":[{"mimeType":"audio/pcm;rate=16000","data":"${Base64.getEncoder().encodeToString(pcm)}"}]}}"""
                    )
                } finally { pcm.fill(0); filled = 0 }
                if (!sent) { fail(GeminiStatus.GEMINI_CLOSED); return true }
                sentAudio = true
            }
        }
        val first = started ?: return false
        // 짧은 서버 턴 분할 뒤의 취소도 우선한다. 완료 신호가 없는 스트림은 확정 전사 후 4초 대기.
        if (pendingSince?.let { at - it >= 1000L } ?: (at - lastText >= SILENCE_MS)) {
            val text = prefix
            if (!interim && text != null && text == phrases.normalizedSentence &&
                !FrunkVoicePolicy.containsCancellation(text) && at - first in 0 until FrunkVoicePolicy.COMMAND_MS) {
                confirmedText = text
                commandStartedAt = first
            }
            reset()
        }
        return commandStartedAt != null
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        fail(if (response?.code == 401 || response?.code == 403) GeminiStatus.GEMINI_AUTH else GeminiStatus.GEMINI_CLOSED)
    }
    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { fail(GeminiStatus.GEMINI_CLOSED) }
    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { fail(GeminiStatus.GEMINI_CLOSED) }

    @Synchronized fun fail(reason: GeminiStatus): Boolean {
        if (!closed) failure = reason
        close()
        return false
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        pcm.fill(0); reset()
        socket?.cancel(); socket = null
        setup.complete(false)
    }

    companion object {
        const val MAX_SESSION_MS = 600_000L
        private const val SILENCE_MS = 4000L
        private const val ENDPOINT = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    }
}
