package com.heytesla.app.speech.product

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.heytesla.app.speech.KoreanSpeechFailure
import com.heytesla.app.speech.KoreanSpeechStreamResult
import com.heytesla.app.speech.SpeechCommandPhraseSet
import com.heytesla.app.vehicle.frunk.FrunkVoicePolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

enum class VoiceEngine { ZIPFORMER, OPENAI_LIVE }
enum class VoiceFallback { NO_KEY, KEY_ERROR, OFFLINE, AUTH, CONNECT_FAILED, TIMEOUT, EMPTY, ERROR }

/** 매번 새로 만든다. 연결 작업은 PCM에 접근하지 않으며 마이크를 열거나 게이트를 소유하지 않는다. */
internal class ProductTranscription(
    phrases: SpeechCommandPhraseSet,
    private val key: () -> OpenAiKey?,
    private val online: () -> Boolean,
    private val now: () -> Long,
    private val stopped: () -> Boolean,
    private val transport: LiveTransport = OpenAiTransport,
    private val connectMs: Long = 1800L,
    private val finalMs: Long = 2500L,
) {
    private val live = LiveTranscription(phrases, stopped, now)
    private var setup: Job? = null
    var engine: VoiceEngine? = null
        private set
    var fallback: VoiceFallback? = null
        private set

    fun listening(scope: CoroutineScope) {
        check(setup == null)
        setup = scope.launch(Dispatchers.IO) {
            val credential = try { key() } catch (_: Exception) { return@launch live.fail(VoiceFallback.KEY_ERROR) }
            if (credential == null) return@launch live.fail(VoiceFallback.NO_KEY)
            if (stopped()) return@launch live.close()
            try {
                if (!online()) return@launch live.fail(VoiceFallback.OFFLINE)
                val ready = withTimeoutOrNull(connectMs) {
                    live.connect(transport, credential)
                    live.awaitReady()
                }
                if (ready == null) live.fail(VoiceFallback.TIMEOUT)
            } catch (cancel: CancellationException) {
                live.close()
                throw cancel
            } catch (_: Exception) { live.fail(VoiceFallback.CONNECT_FAILED) }
        }
    }

    fun append(buffer: ProductUtteranceBuffer) = live.append(buffer)
    fun abort() = live.close()

    suspend fun close() {
        live.close()
        setup?.cancelAndJoin()
    }

    suspend fun discard() {
        live.discard()
        close()
    }

    /** verify·마이크 해제 뒤에만 호출. 유효한 부정/불일치 결과를 다른 엔진으로 재시도하지 않는다. */
    suspend fun decode(buffer: ProductUtteranceBuffer, owner: ProductVad,
        local: (ProductUtteranceBuffer, () -> Boolean) -> KoreanSpeechStreamResult): KoreanSpeechStreamResult {
        check(buffer.verifiedBy(owner) && setup != null)
        val start = now()
        val onset = requireNotNull(buffer.startedAt)
        fun canceled() = stopped() || now() - onset !in 0 until FrunkVoicePolicy.COMMAND_MS
        val budget = minOf(finalMs, FrunkVoicePolicy.COMMAND_MS - (start - onset))
        val final = try {
            if (!canceled()) withTimeoutOrNull(budget) {
                if (live.awaitReady() && !canceled()) {
                    live.commit(buffer)
                    live.awaitFinal()
                }
            }
            live.finish()
        } finally { close() }
        val elapsed = now() - start
        if (canceled()) return KoreanSpeechStreamResult(null, KoreanSpeechFailure.CANCELED, elapsed,
            null, 0, false, true, false)
        if (final != null) {
            engine = VoiceEngine.OPENAI_LIVE
            val received = final.receivedAt - start
            if (final.text == null || received !in 0 until budget) {
                return KoreanSpeechStreamResult(null, KoreanSpeechFailure.DECODE_FAILED, elapsed,
                    null, 0, false, true, false)
            }
            return KoreanSpeechStreamResult(final.text, null, received, elapsed - received, buffer.bytes, true, true, false)
        }
        engine = VoiceEngine.ZIPFORMER
        fallback = live.failure ?: VoiceFallback.TIMEOUT
        return local(buffer, ::canceled).copy(decodeMs = now() - start)
    }

    companion object {
        fun online(context: Context): Boolean {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
            val network = manager.activeNetwork ?: return false
            val caps = manager.getNetworkCapabilities(network) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
    }
}
