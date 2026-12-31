package com.heytesla.app.speech.product

import com.heytesla.app.speech.SpeechCommandDecision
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

/** 원문은 전용 결과 저장 경로에만 전달하고 일반 진단과 분리한다. */
internal class GeminiTurn(val text: String, val startedAt: Long, val diagnostic: ProductVoiceDiagnostic)

/** 한 소켓에서 확정 전사 조각을 턴 단위로만 판정한다. */
internal class GeminiLiveStream(
    private val phrases: SpeechCommandPhraseSet,
    private val now: () -> Long,
    private val transport: GeminiTransport = GoogleLive,
    private val onMismatch: (GeminiTurn) -> Unit = {},
) : WebSocketListener(), AutoCloseable {
    private val setup = CompletableDeferred<Boolean>()
    private var socket: WebSocket? = null
    private var closed = false
    private var ready = false
    private val pcm = ByteArray(3200)
    private var filled = 0
    private var started: Long? = null
    private var lastText = 0L
    private val transcript = StringBuilder()
    private var invalid = false
    private var peak = CapturePeakRms()
    private var captureStart: Long? = null
    private var sentAudio = false
    private var interim = false
    @Volatile var failure: GeminiStatus? = null
        private set
    @Volatile var acceptedTurn: GeminiTurn? = null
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
        val words = linkedSetOf("프렁크", "프렁크 열어줘", "프렁크 열어")
        if (phrases.displayWakeWord.isNotBlank()) {
            words.addAll(phrases.displayWakeWord.split(' ').filter(String::isNotBlank))
        }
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
        if (closed || acceptedTurn != null) return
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
        val at = now()
        if (activity == "ACTIVITY_START" && started == null) {
            started = at
            lastText = at
            captureStart = at
            peak = CapturePeakRms()
        }
        val input = content?.optJSONObject("inputTranscription")
        val partial = content?.has("interimInputTranscription") == true || input?.opt("finished") == false
        if (input != null || partial) {
            if (started != null && at - lastText >= SILENCE_MS) reset()
            if (started == null) started = at
            lastText = at
            interim = partial
            val fragment = input?.opt("text") as? String
            if (!partial) {
                // 잘린 접두사나 뒷부분만으로 명령을 만들지 않는다.
                if (fragment == null || fragment.length > ProductVoiceTranscriptStore.MAX_TEXT_CHARS - transcript.length) {
                    invalid = true
                } else if (!invalid) transcript.append(fragment)
            }
        }
        val ended = content?.optBoolean("turnComplete") == true ||
            content?.optBoolean("generationComplete") == true || activity == "ACTIVITY_END"
        if (ended) finishTurn(at)
    }

    private fun finishTurn(at: Long, captureEnd: Long = at) {
        val first = started ?: return
        if (interim || invalid || transcript.isBlank()) {
            reset()
            return
        }
        val text = transcript.toString()
        val candidate = SpeechCommandParser.decide(text, phrases) == SpeechCommandDecision.FRUNK_OPEN_CANDIDATE
        if (candidate && at - first !in 0 until FrunkVoicePolicy.COMMAND_MS) {
            reset()
            return
        }
        val turn = GeminiTurn(text, first, ProductVoiceDiagnostic(
            outcome = if (candidate) "ACCEPTED" else "GRAMMAR_NO_MATCH",
            engine = VoiceEngine.GEMINI_LIVE, geminiStatus = GeminiStatus.GEMINI_READY,
            captureMs = (captureEnd - (captureStart ?: first)).coerceAtLeast(0), peakRms = peak.value(),
            microphoneReleased = false, streamCleanupConfirmed = false, recognizerCleanupConfirmed = false,
        ))
        reset()
        if (candidate) acceptedTurn = turn else onMismatch(turn)
    }

    private fun reset() {
        started = null
        transcript.clear()
        invalid = false
        interim = false
        captureStart = null
        peak = CapturePeakRms()
    }

    fun networkReady(online: () -> Boolean): Boolean {
        val available = try { online() } catch (_: Exception) { false }
        return available || fail(GeminiStatus.GEMINI_OFFLINE)
    }

    /** AudioRecord 스레드에서 호출한다. true면 캡처를 종료하고 반드시 해제한 뒤에만 판정한다. */
    @Synchronized fun consume(chunk: ByteArray, count: Int, at: Long): Boolean {
        if (closed || acceptedTurn != null) return true
        if (!ready) return false
        if (count > 0) {
            if (captureStart == null) captureStart = at
            peak.accept(chunk, count)
        }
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
        // 완료 신호가 누락돼도 최종 판정 시각에 발화 기한을 확인한다.
        if (started != null && at - lastText >= SILENCE_MS) finishTurn(at, captureEnd = lastText)
        return acceptedTurn != null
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
