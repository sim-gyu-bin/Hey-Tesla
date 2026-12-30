package com.heytesla.app.speech.product

import android.content.Context
import com.heytesla.app.speech.KoreanSpeechCleanup
import com.heytesla.app.speech.KoreanSpeechFailure
import com.heytesla.app.speech.KoreanSpeechPreparation
import com.heytesla.app.speech.KoreanSpeechRecognizer
import com.heytesla.app.speech.SpeechCommandPhraseSet
import com.heytesla.app.speech.KoreanSpeechStreamResult
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

internal interface ProductVad {
    enum class State { QUIET, SPEECH, END }
    fun reset()
    fun primary(window: FloatArray): State
    fun secondary(window: FloatArray): Boolean
}

/** 한 lease의 두 Silero와 선택적 Zipformer. ASR 로드는 VAD를 막지 않고 decode·close만 기다린다. */
internal class ProductVoiceModels private constructor(
    val phrases: SpeechCommandPhraseSet,
    private val backend: KoreanSpeechRecognizer.Backend,
    private var local: KoreanSpeechPreparation?,
    private val endpoint: Detector,
    private val guard: Detector,
    private val now: () -> Long,
) : ProductVad {
    data class Preparation(
        val owner: ProductVoiceModels?,
        val failure: KoreanSpeechFailure?,
        val loadMs: Long?,
        val recognizerCleanupConfirmed: Boolean,
    )

    fun interface Backend {
        fun load(config: VadModelConfig): Detector
    }

    interface Detector {
        fun reset()
        fun accept(window: FloatArray): ProductVad.State
        fun release()
    }

    private class NativeDetector(private val vad: Vad) : Detector {
        override fun reset() = vad.reset()
        override fun accept(window: FloatArray): ProductVad.State {
            vad.acceptWaveform(window)
            return when {
                vad.isSpeechDetected() -> ProductVad.State.SPEECH
                !vad.empty() -> ProductVad.State.END
                else -> ProductVad.State.QUIET
            }
        }
        override fun release() = vad.release()
    }

    private var closed: KoreanSpeechCleanup? = null
    private val asrLock = Any()
    @Volatile private var closing = false

    /** 소켓 스레드는 작업만 예약한다. 백그라운드는 VAD 잠금을 잡지 않고, 종료 뒤 도착하면 생성하지 않는다. */
    fun warmLocal(scope: CoroutineScope, stopped: () -> Boolean, onFailure: (KoreanSpeechFailure) -> Unit) {
        scope.launch(Dispatchers.IO) {
            synchronized(asrLock) {
                if (closing || stopped()) return@synchronized
                val failure = prepareLocal { closing || stopped() }
                // 발화 전 대기는 무기한이다. 두 엔진 모두 사용할 수 없으면 다음 PCM을 기다리지 않는다.
                if (failure != null && !closing && !stopped()) onFailure(failure)
            }
        }
    }

    /** 인계·재대기 사이에 음영으로 바뀌면 다음 마이크 개방 전에 로컬 준비를 끝낸다. */
    @Synchronized fun beforeCapture(status: OpenAiKeyStatus, online: () -> Boolean,
        canceled: () -> Boolean): KoreanSpeechFailure? {
        check(closed == null)
        return synchronized(asrLock) {
            if (local == null && ProductVoicePreload.deferLocal(status, online)) null else prepareLocal(canceled)
        }
    }

    /** local == null은 아직 시도하지 않은 경우뿐이다. 실패·취소 후 같은 lease에서 재생성하지 않는다. */
    private fun prepareLocal(canceled: () -> Boolean): KoreanSpeechFailure? {
        if (local == null) {
            local = KoreanSpeechPreparation(null, KoreanSpeechFailure.LOAD_FAILED, null, false)
            local = KoreanSpeechRecognizer.prepare(backend, now, phrases, canceled)
        }
        return local?.failure
    }

    @Synchronized override fun reset() {
        check(closed == null)
        // reset은 queue, 잔여 표본, 모델 상태를 함께 비운다. flush로 끝무음을 만들지 않는다.
        endpoint.reset()
        guard.reset()
    }

    @Synchronized override fun primary(window: FloatArray): ProductVad.State {
        check(closed == null)
        return endpoint.accept(window)
    }

    @Synchronized override fun secondary(window: FloatArray): Boolean {
        check(closed == null)
        return guard.accept(window) == ProductVad.State.SPEECH
    }

    @Synchronized fun decode(utterance: ProductUtteranceBuffer, canceled: () -> Boolean): KoreanSpeechStreamResult {
        check(closed == null && (utterance.verifiedBy(this) || utterance.allowsBackup(this)))
        val recognizer = synchronized(asrLock) {
            val failure = prepareLocal(canceled)
            if (failure == KoreanSpeechFailure.CANCELED && local?.recognizerCleanupConfirmed == true) local = null
            local?.owner ?: return KoreanSpeechStreamResult(null, failure, null, null, 0, false, true, false)
        }
        return recognizer.decode(requireNotNull(utterance.pcm), utterance.bytes, canceled)
    }

    /** 기존 recognizer 정리 비트는 제품에서는 두 VAD까지 모두 닫혔을 때만 참이다. */
    @Synchronized fun close(): KoreanSpeechCleanup {
        closed?.let { return it }
        closing = true
        val start = now()
        val prepared = synchronized(asrLock) { local }
        val guardClean = release(guard)
        val endpointClean = release(endpoint)
        val result = prepared?.owner?.close() ?: KoreanSpeechCleanup(
            streamCleanupConfirmed = true,
            recognizerCleanupConfirmed = prepared?.recognizerCleanupConfirmed ?: true,
            cleanupMs = 0L,
        )
        return result.copy(
            recognizerCleanupConfirmed = result.recognizerCleanupConfirmed && endpointClean && guardClean,
            cleanupMs = now() - start,
        ).also { closed = it }
    }

    companion object {
        private const val MODEL = "silero-vad/silero_vad.int8.onnx"

        fun prepare(context: Context, now: () -> Long, phrases: SpeechCommandPhraseSet,
            deferLocal: Boolean, canceled: () -> Boolean): Preparation {
            val assets = context.assets
            // 누락된 asset을 native 로더에 넘기면 JVM 예외 대신 프로세스가 종료될 수 있다.
            if (canceled()) return Preparation(null, KoreanSpeechFailure.CANCELED, null, true)
            val available = try {
                assets.openFd(MODEL).use { it.length == 212_860L }
            } catch (_: IOException) {
                false
            }
            if (!available) return Preparation(null, KoreanSpeechFailure.MODEL_MISSING, null, true)
            return prepare(KoreanSpeechRecognizer.AssetBackend(context),
                Backend { config -> NativeDetector(Vad(assets, config)) }, now, phrases, deferLocal, canceled)
        }

        fun prepare(asr: KoreanSpeechRecognizer.Backend, backend: Backend, now: () -> Long,
            phrases: SpeechCommandPhraseSet, deferLocal: Boolean, canceled: () -> Boolean): Preparation {
            val start = now()
            val local = if (deferLocal) null else KoreanSpeechRecognizer.prepare(asr, now, phrases, canceled)
            if (local != null && local.owner == null) return Preparation(null, local.failure, local.loadMs,
                local.recognizerCleanupConfirmed)
            fun elapsed() = now() - start
            var endpoint: Detector? = null
            var guard: Detector? = null
            fun abort(failure: KoreanSpeechFailure): Preparation {
                val loadMs = elapsed()
                val guardClean = release(guard)
                val endpointClean = release(endpoint)
                val cleanup = local?.owner?.close()
                // 생성 도중 throw한 객체는 주소를 받지 못했다. 나머지를 모두 닫아도 정리 불명이다.
                val clean = failure != KoreanSpeechFailure.LOAD_FAILED && guardClean && endpointClean &&
                    cleanup?.streamCleanupConfirmed != false && cleanup?.recognizerCleanupConfirmed != false
                return Preparation(null, failure, loadMs, clean)
            }
            try {
                if (!canceled()) endpoint = backend.load(config(silence = 0.640f, threshold = 0.42f))
                if (endpoint != null && !canceled()) guard = backend.load(config(silence = 0.224f, threshold = 0.50f))
            } catch (_: Exception) {
                return abort(KoreanSpeechFailure.LOAD_FAILED)
            } catch (_: LinkageError) {
                return abort(KoreanSpeechFailure.LOAD_FAILED)
            }
            if (endpoint == null || guard == null || canceled()) return abort(KoreanSpeechFailure.CANCELED)
            return Preparation(ProductVoiceModels(phrases, asr, local, endpoint, guard, now), null, elapsed(), false)
        }

        private fun release(detector: Detector?): Boolean = try {
            detector?.release()
            true
        } catch (_: Exception) {
            false
        } catch (_: LinkageError) {
            false
        }

        private fun config(silence: Float, threshold: Float) = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = MODEL, threshold = threshold,
                windowSize = ProductUtteranceBuffer.WINDOW, minSpeechDuration = 0.096f,
                minSilenceDuration = silence, maxSpeechDuration = 12f,
            ),
            sampleRate = ProductUtteranceBuffer.RATE, numThreads = 1, provider = "cpu",
        )
    }
}
