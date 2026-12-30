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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

enum class VoiceEngine { ZIPFORMER, OPENAI_LIVE }
enum class VoiceFallback {
    NO_KEY, KEY_ERROR, OFFLINE, AUTH, CONNECT_FAILED, CONNECT_TIMEOUT, FINAL_TIMEOUT, EMPTY, ERROR, NOT_READY, TAIL_ACTIVE
}

/** 매번 새로 만든다. 연결 작업은 PCM에 접근하지 않으며 마이크를 열거나 게이트를 소유하지 않는다. */
internal class ProductTranscription(
    phrases: SpeechCommandPhraseSet,
    private val key: () -> OpenAiKey?,
    private val online: () -> Boolean,
    private val now: () -> Long,
    private val stopped: () -> Boolean,
    onEarlyFailure: () -> Unit,
    private val transport: LiveTransport = OpenAiTransport,
    private val connectMs: Long = CONNECT_MS,
    private val finalMs: Long = 2500L,
) {
    private val live = LiveTranscription(phrases, stopped, now, onEarlyFailure)
    private var setup: Job? = null
    private var readyTimer: Job? = null
    var engine: VoiceEngine? = null
        private set
    var fallback: VoiceFallback? = null
        private set

    /** 실제 녹음 시작은 이 함수가 true를 반환하고 AudioRecord가 다시 봉인 여부를 확인한 뒤다. */
    suspend fun beforeStart(scope: CoroutineScope, signal: suspend () -> Boolean): Boolean {
        if (stopped()) return false
        listening(scope)
        var proceed = false
        try {
            proceed = signal() && !stopped()
            return proceed
        } finally {
            if (!proceed) abort()
        }
    }

    private fun listening(scope: CoroutineScope) {
        check(setup == null)
        live.startWindow(connectMs)
        // 동기식 KeyStore·네트워크 조회가 반환하지 않아도 로컬 준비를 시작할 수 있어야 한다.
        readyTimer = scope.launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            if (withTimeoutOrNull(connectMs) { live.awaitReady() } == null) live.connectionExpired()
        }
        setup = scope.launch(Dispatchers.IO) {
            if (!live.preparing()) return@launch
            val credential = try { key() } catch (_: Exception) { return@launch live.fail(VoiceFallback.KEY_ERROR) }
            if (!live.preparing()) return@launch
            if (credential == null) return@launch live.fail(VoiceFallback.NO_KEY)
            try {
                if (!online()) return@launch live.fail(VoiceFallback.OFFLINE)
                live.connect(transport, credential)
            } catch (cancel: CancellationException) {
                live.close()
                throw cancel
            } catch (_: Exception) { live.fail(VoiceFallback.CONNECT_FAILED) }
        }
    }

    fun append(buffer: ProductUtteranceBuffer) = live.append(buffer)
    fun abort() {
        live.close()
        setup?.cancel()
        readyTimer?.cancel()
    }

    suspend fun close() {
        abort()
        readyTimer?.join()
        setup?.join()
    }

    suspend fun discard() {
        live.discard()
        close()
    }

    sealed interface Review {
        data object Verified : Review
        data object Rejected : Review
        data object Canceled : Review
        class FullAudio(val result: KoreanSpeechStreamResult) : Review
    }

    /** 마이크 해제 후에만 진입한다. Live 결과가 있거나 꼬리가 잘렸으면 재해석하지 않는다. */
    suspend fun review(buffer: ProductUtteranceBuffer, owner: ProductVad,
        local: ((ProductUtteranceBuffer, () -> Boolean) -> KoreanSpeechStreamResult)? = null): Review {
        if (local == null) return reviewAudio(buffer, owner, null)
        return buffer.withBackupWindow(owner) { reviewAudio(buffer, owner, local) }
    }

    private suspend fun reviewAudio(buffer: ProductUtteranceBuffer, owner: ProductVad,
        local: ((ProductUtteranceBuffer, () -> Boolean) -> KoreanSpeechStreamResult)?): Review {
        check(setup != null)
        val onset = requireNotNull(buffer.startedAt)
        val start = now()
        var committed = false
        fun canceled() = stopped() || now() - onset !in 0 until FrunkVoicePolicy.COMMAND_MS
        var commitAt = 0L
        val verified = buffer.verifyForLive(owner) { safeForFullLive ->
            commitAt = now()
            if (!safeForFullLive) fallback = VoiceFallback.TAIL_ACTIVE
            else if (!stopped() && commitAt - onset in 0 until FrunkVoicePolicy.COMMAND_MS) {
                committed = live.commit(buffer)
                if (!committed && live.failure == null && !canceled()) {
                    val waitMs = minOf(1_500L, FrunkVoicePolicy.COMMAND_MS - (now() - onset))
                    if (withTimeoutOrNull(waitMs) { live.awaitReady() } == true && !canceled()) {
                        commitAt = now()
                        committed = live.commit(buffer)
                    }
                }
            }
        }
        if (verified) return Review.Verified
        val budget = minOf(finalMs, FrunkVoicePolicy.COMMAND_MS - (commitAt - onset))
        val final = try {
            if (committed) withTimeoutOrNull(budget - (now() - commitAt)) { live.awaitFinal() }
            live.finish()
        } finally { abort() }
        val end = now()
        if (final?.redactedCancellation == true) return Review.Canceled
        if (!committed || stopped() || end - onset !in 0 until FrunkVoicePolicy.COMMAND_MS ||
            final?.text == null || final.receivedAt - commitAt !in 0 until budget) {
            fallback = fallback ?: live.failure ?: when {
                !committed -> VoiceFallback.NOT_READY
                final != null && final.text == null -> VoiceFallback.ERROR
                else -> VoiceFallback.FINAL_TIMEOUT
            }
            if (final == null && local != null && !canceled()) {
                when (fallback) {
                    VoiceFallback.OFFLINE, VoiceFallback.CONNECT_TIMEOUT, VoiceFallback.CONNECT_FAILED,
                    VoiceFallback.NO_KEY, VoiceFallback.NOT_READY -> {
                        if (buffer.checkBackupSpeech(owner) && !canceled()) {
                            engine = VoiceEngine.ZIPFORMER
                            return Review.FullAudio(local(buffer, ::canceled))
                        }
                    }
                    else -> Unit
                }
            }
            return Review.Rejected
        }
        engine = VoiceEngine.OPENAI_LIVE
        return Review.FullAudio(KoreanSpeechStreamResult(final.text, null, final.receivedAt - start,
            end - final.receivedAt, buffer.bytes, true, true, false))
    }

    /** verify·마이크 해제 뒤에만 호출. 유효한 부정/불일치 결과를 다른 엔진으로 재시도하지 않는다. */
    suspend fun decode(buffer: ProductUtteranceBuffer, owner: ProductVad,
        local: (ProductUtteranceBuffer, () -> Boolean) -> KoreanSpeechStreamResult): KoreanSpeechStreamResult {
        check(buffer.verifiedBy(owner) && setup != null)
        val start = now()
        val onset = requireNotNull(buffer.startedAt)
        fun canceled() = stopped() || now() - onset !in 0 until FrunkVoicePolicy.COMMAND_MS
        // 준비 대기와 commit 후 대기를 분리하되 두 구간 모두 원래 발화 기한 안에서만 허용한다.
        var commitAt = start
        var budget = 0L
        val final = try {
            val ready = if (canceled()) false else withTimeoutOrNull(
                FrunkVoicePolicy.COMMAND_MS - (start - onset)
            ) { live.awaitReady() }
            if (ready == true && !canceled()) {
                commitAt = now()
                budget = minOf(finalMs, FrunkVoicePolicy.COMMAND_MS - (commitAt - onset))
                withTimeoutOrNull(budget) {
                    if (live.commit(buffer)) live.awaitFinal()
                }
            }
            live.finish()
        } finally { abort() } // 로컬 인식과 겹쳐 정리하고, 회차 finally에서 close로 실제 반환까지 기다린다.
        val elapsed = now() - start
        if (canceled()) return KoreanSpeechStreamResult(null, KoreanSpeechFailure.CANCELED, elapsed,
            null, 0, false, true, false)
        if (final != null) {
            engine = VoiceEngine.OPENAI_LIVE
            val received = final.receivedAt - start
            if (final.text == null || final.receivedAt - commitAt !in 0 until budget) {
                return KoreanSpeechStreamResult(null, KoreanSpeechFailure.DECODE_FAILED, elapsed,
                    null, 0, false, true, false)
            }
            return KoreanSpeechStreamResult(final.text, null, received, elapsed - received, buffer.bytes, true, true, false)
        }
        engine = VoiceEngine.ZIPFORMER
        fallback = live.failure ?: VoiceFallback.FINAL_TIMEOUT
        return local(buffer, ::canceled).copy(decodeMs = now() - start)
    }

    companion object {
        const val CONNECT_MS = 3500L

        fun online(context: Context): Boolean {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
            val network = manager.activeNetwork ?: return false
            val caps = manager.getNetworkCapabilities(network) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
    }
}
