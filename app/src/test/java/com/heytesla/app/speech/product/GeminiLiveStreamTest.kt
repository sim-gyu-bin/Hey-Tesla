package com.heytesla.app.speech.product

import android.media.AudioManager
import com.heytesla.app.logging.ProductVoiceDiagnosticJson
import com.heytesla.app.speech.SpeechCommandPhraseSet
import com.heytesla.app.speech.SpeechCommandPhrases
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GeminiLiveStreamTest {
    private var now = 100L
    private val read = { GeminiKey.parse("AIza" + "z".repeat(32)) }
    private val pcm = ByteArray(3200) { it.toByte() }
    private inner class Socket(val code: Int = 101, val auto: Boolean = true) : GeminiTransport, WebSocket {
        lateinit var listener: WebSocketListener
        lateinit var setup: JSONObject
        var audioPackets = 0
        var canceled = false
        var opens = 0
        override fun open(request: Request, listener: WebSocketListener): WebSocket {
            opens++
            assertEquals("generativelanguage.googleapis.com", request.url.host)
            assertTrue(request.url.isHttps && request.url.query == null)
            assertTrue(request.header("x-goog-api-key") != null)
            this.listener = listener
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("test").build()
            if (code != 101) listener.onFailure(this, IOException("private failure"), response)
            else listener.onOpen(this, response)
            return this
        }
        override fun request(): Request = error("unused")
        override fun queueSize() = 0L
        override fun close(code: Int, reason: String?) = true
        override fun cancel() { canceled = true }
        override fun send(bytes: ByteString): Boolean = error("expected JSON")
        override fun send(text: String): Boolean {
            val json = JSONObject(text)
            if (json.has("setup")) {
                setup = json.getJSONObject("setup")
                if (auto) ready()
            } else {
                val audio = json.getJSONObject("realtimeInput").getJSONArray("mediaChunks").getJSONObject(0)
                assertEquals("audio/pcm;rate=16000", audio.getString("mimeType"))
                assertArrayEquals(pcm, Base64.getDecoder().decode(audio.getString("data")))
                audioPackets++
            }
            return true
        }
        fun ready() = listener.onMessage(this, """{"setupComplete":{}}""".encodeUtf8())
        fun event(content: String) = listener.onMessage(this, """{"serverContent":{$content}}""")
        fun transcript(text: String) = event(""""inputTranscription":{"text":"$text"}""")
        fun activity(type: String, withContent: Boolean = true) {
            val content = if (withContent) """"serverContent":{},""" else ""
            listener.onMessage(this, """{${content}"voiceActivity":{"type":"$type","audioOffset":"1.2s"}}""".encodeUtf8())
        }
        fun final(text: String, end: Boolean = true) = event(""""inputTranscription":{"text":"$text"},"turnComplete":$end""")
    }

    @Test fun handshakeBeforeAudioAndCustomWakeRequired() = runBlocking {
        val socket = Socket(auto = false)
        val phrases = SpeechCommandPhraseSet("헤이 테슬라", "프렁크 열어줘")
        val stream = GeminiLiveStream(phrases, { now }, socket)
        val ready = async(start = CoroutineStart.UNDISPATCHED) { stream.connect(read) { true } }
        assertFalse(stream.consume(pcm, pcm.size, now))
        assertEquals(0, socket.audioPackets)
        socket.ready(); assertTrue(ready.await())
        val setup = socket.setup
        assertEquals("models/gemini-transcribe-live-1", setup.getString("model"))
        assertEquals("TEXT", setup.getJSONObject("generationConfig").getJSONArray("responseModalities").getString(0))
        val transcription = setup.getJSONObject("inputAudioTranscription")
        assertEquals("ko-KR", transcription.getJSONArray("languageCodes").getString(0))
        val words = transcription.getJSONArray("customVocabulary")
        assertEquals(listOf("프렁크", "트렁크", "테슬라", "충전구", "헤이"), (0 until words.length()).map(words::getString))
        val vad = setup.getJSONObject("realtimeInputConfig").getJSONObject("automaticActivityDetection")
        assertFalse(vad.getBoolean("disabled"))
        assertEquals("START_SENSITIVITY_HIGH", vad.getString("startOfSpeechSensitivity"))
        assertEquals("END_SENSITIVITY_HIGH", vad.getString("endOfSpeechSensitivity"))
        assertEquals(300, vad.getInt("prefixPaddingMs")); assertEquals(300, vad.getInt("silenceDurationMs"))
        for (i in pcm.indices step 640) stream.consume(pcm.copyOfRange(i, i + 640), 640, now)
        assertEquals(1, socket.audioPackets)
        socket.final("프렁크 열어줘"); now += 1500
        assertFalse(stream.consume(pcm, 0, now))
        socket.final("헤이 테슬라 프렁크 열어줘", false); now += 3999
        assertFalse(stream.consume(pcm, 0, now))
        assertTrue(stream.consume(pcm, 0, ++now))
        assertEquals(phrases.normalizedSentence, stream.confirmedText)
        stream.close(); assertTrue(socket.canceled)
    }

    @Test fun oneSocketManyTurnsNeverAcceptsInterimInterruptedOrTrailingCancellation() = runBlocking {
        val socket = Socket()
        val stream = GeminiLiveStream(SpeechCommandPhrases, { now }, socket)
        assertTrue(stream.connect(read) { true })
        stream.consume(pcm, pcm.size, now)
        for (text in listOf("오늘 날씨", "프렁크 열지 마", "트렁크 열어줘", "프렁크 열어줘 아니", "취소")) {
            socket.final(text); now += 1300
            assertFalse(stream.consume(pcm, pcm.size, now))
        }
        socket.event(""""interimInputTranscription":{"text":"프렁크 열어줘"},"turnComplete":true""")
        now += 4000; assertFalse(stream.consume(pcm, 0, now))
        socket.final("프렁크 열어줘"); socket.event(""""interrupted":true""")
        now += 1100; assertFalse(stream.consume(pcm, 0, now))
        socket.final("프렁크 열어줘"); now += 700; socket.final("아니")
        now += 1000; assertFalse(stream.consume(pcm, 0, now))
        socket.final("프렁크", false); socket.final(" 열어줘.")
        now += 999; assertFalse(stream.consume(pcm, 0, now))
        assertTrue(stream.consume(pcm, 0, ++now))
        assertEquals(1, socket.opens)
        stream.close()
        val session = prepared()
        assertTrue(session.beginCapture())
        val text = requireNotNull(stream.confirmedText)
        val first = requireNotNull(stream.commandStartedAt)
        assertEquals(ProductVoiceSession.Decision.STOP, session.acceptStream(text, first, now))
        session.captureFinished(true, true)
        assertEquals(ProductVoiceSession.Decision.ACCEPTED, session.acceptStream(text, first, now))
    }

    private suspend fun listening(socket: Socket) = GeminiLiveStream(SpeechCommandPhrases, { now }, socket).apply {
        assertTrue(connect(read) { true })
        assertFalse(consume(pcm, pcm.size, now))
    }

    @Test fun generationCompleteStartsGraceOnceDespiteLaterActivityEnd() = runBlocking {
        val socket = Socket()
        listening(socket).use { stream ->
            socket.transcript("프렁크 열어 줘.")
            socket.event(""""generationComplete":true""")
            now += 150
            socket.activity("ACTIVITY_END")
            now += 849
            assertFalse(stream.consume(pcm, 0, now))
            assertTrue(stream.consume(pcm, 0, ++now))
            assertEquals(SpeechCommandPhrases.normalizedSentence, stream.confirmedText)
        }
    }

    @Test fun newActivitySeparatesCommandFromPreviousNonCommandWithinFourSeconds() = runBlocking {
        val socket = Socket()
        listening(socket).use { stream ->
            socket.transcript("트렁크 열어 줘.")
            socket.event(""""generationComplete":true""")
            socket.activity("ACTIVITY_END")
            now += 1000
            socket.activity("ACTIVITY_START")
            val commandAt = now
            socket.transcript(" 프렁크 열어 줘.")
            socket.event(""""generationComplete":true""")
            socket.activity("ACTIVITY_END")
            now += 1000
            assertTrue(stream.consume(pcm, 0, now))
            assertEquals(commandAt, stream.commandStartedAt)
            assertEquals(SpeechCommandPhrases.normalizedSentence, stream.confirmedText)
        }
    }

    @Test fun activityStartCancelsPendingCommandBeforeCancellationTextArrives() = runBlocking {
        val socket = Socket()
        listening(socket).use { stream ->
            socket.transcript("프렁크 열어 줘.")
            socket.activity("ACTIVITY_END")
            now += 600
            socket.activity("ACTIVITY_START", withContent = false)
            now += 400
            assertFalse(stream.consume(pcm, 0, now))
            socket.transcript(" 아니.")
            socket.activity("ACTIVITY_END", withContent = false)
            now += 4000
            assertFalse(stream.consume(pcm, 0, now))
            assertNull(stream.commandStartedAt)
            assertNull(stream.confirmedText)
        }
    }

    @Test fun activityEndAloneCompletesTranscriptionWithoutServerContent() = runBlocking {
        val socket = Socket()
        listening(socket).use { stream ->
            socket.transcript("프렁크 열어 줘.")
            socket.activity("ACTIVITY_END", withContent = false)
            now += 1000
            assertTrue(stream.consume(pcm, 0, now))
            assertEquals(SpeechCommandPhrases.normalizedSentence, stream.confirmedText)
        }
    }

    private fun prepared() = ProductVoiceSession().apply {
        check(start()); check(beginPreparation()); preparationFinished(true, false, null)
    }

    @Test fun callAndSilencingDiscardOldAudioBeforeReopening() = runBlocking {
        val session = prepared()
        for (reason in listOf(ProductVoiceSession.AUDIO_MODE, ProductVoiceSession.SILENCED)) {
            val socket = Socket()
            val stream = GeminiLiveStream(SpeechCommandPhrases, { now }, socket)
            assertTrue(stream.connect(read) { true }); assertTrue(session.beginCapture())
            stream.consume(pcm, pcm.size, now); socket.final("프렁크 열어줘")
            stream.close(); session.captureFinished(true, true)
            assertTrue(session.retryInterrupted(reason, null)); assertTrue(socket.canceled)
            val modes = ArrayDeque(listOf(AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION, AudioManager.MODE_NORMAL))
            var waited = 0L
            assertTrue(awaitAudioReady(reason, { true }, { modes.removeFirst() }) { waited += it })
            assertEquals(if (reason == ProductVoiceSession.SILENCED) 2000L else 1000L, waited)
            now += waited; assertNull(stream.commandStartedAt); assertTrue(session.canCapture)
        }
    }

    @Test fun offlineAuthOrDroppedConnectionUsesLocalNotOtherCloud() = runBlocking {
        for (code in listOf(0, 401, 403, 101)) {
            val socket = Socket(code)
            val stream = GeminiLiveStream(SpeechCommandPhrases, { now }, socket)
            val connected = stream.connect(read) { code != 0 }
            assertEquals(code == 101, connected)
            if (connected) {
                stream.consume(pcm, pcm.size, now); socket.final("프렁크 열어줘")
                socket.listener.onFailure(socket, IOException("private failure"), null)
                assertTrue(stream.consume(pcm, 0, now + 2000)); assertNull(stream.confirmedText)
            }
            assertEquals(if (code == 0) 0 else 1, socket.opens)
            val reason = when (code) {
                0 -> GeminiStatus.GEMINI_OFFLINE
                101 -> GeminiStatus.GEMINI_CLOSED
                else -> GeminiStatus.GEMINI_AUTH
            }
            assertEquals(reason, stream.failure)
            val report = buildString { ProductVoiceDiagnosticJson.appendTo(this,
                ProductVoiceDiagnostic("FAILURE", engine = VoiceEngine.GEMINI_LIVE, geminiStatus = stream.failure)) }
            assertTrue(report.contains(reason.name)); assertFalse(report.contains("private")); assertFalse(report.contains("AIza"))
            val turn = SyntheticVoiceTurn()
            try {
                turn.feed(); assertTrue(turn.buffer.verify()); turn.decode()
                assertEquals(1, turn.localCalls)
            } finally { turn.buffer.clear() }
        }
    }
}
