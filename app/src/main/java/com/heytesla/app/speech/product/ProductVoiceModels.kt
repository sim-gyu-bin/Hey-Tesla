package com.heytesla.app.speech.product

import android.content.res.AssetManager
import com.heytesla.app.speech.KoreanSpeechCleanup
import com.heytesla.app.speech.KoreanSpeechFailure
import com.heytesla.app.speech.KoreanSpeechPreparation
import com.heytesla.app.speech.KoreanSpeechRecognizer
import com.heytesla.app.speech.SpeechCommandPhraseSet
import com.heytesla.app.speech.KoreanSpeechStreamResult
import com.heytesla.app.speech.PreparedKoreanSpeechRecognizer
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.IOException

internal interface ProductVad {
    enum class State { QUIET, SPEECH, END }
    fun reset()
    fun primary(window: FloatArray): State
    fun secondary(window: FloatArray): Boolean
}

/** 한 lease에서만 사용하는 Zipformer와 서로 상태를 공유하지 않는 두 Silero 인스턴스. */
internal class ProductVoiceModels private constructor(
    private val recognizer: PreparedKoreanSpeechRecognizer,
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

    val phrases get() = recognizer.phrases
    private var closed: KoreanSpeechCleanup? = null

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
        check(closed == null && utterance.verifiedBy(this))
        return recognizer.decode(requireNotNull(utterance.pcm), utterance.bytes, canceled)
    }

    /** 기존 recognizer 정리 비트는 제품에서는 두 VAD까지 모두 닫혔을 때만 참이다. */
    @Synchronized fun close(): KoreanSpeechCleanup {
        closed?.let { return it }
        val start = now()
        val guardClean = release(guard)
        val endpointClean = release(endpoint)
        val result = recognizer.close()
        return result.copy(
            recognizerCleanupConfirmed = result.recognizerCleanupConfirmed && endpointClean && guardClean,
            cleanupMs = now() - start,
        ).also { closed = it }
    }

    companion object {
        private const val MODEL = "silero-vad/silero_vad.int8.onnx"

        fun prepare(assets: AssetManager, now: () -> Long, phrases: SpeechCommandPhraseSet,
            canceled: () -> Boolean): Preparation {
            // 누락된 asset을 native 로더에 넘기면 JVM 예외 대신 프로세스가 종료될 수 있다.
            if (canceled()) return Preparation(null, KoreanSpeechFailure.CANCELED, null, true)
            val available = try {
                assets.openFd(MODEL).use { it.length == 212_860L }
            } catch (_: IOException) {
                false
            }
            if (!available) return Preparation(null, KoreanSpeechFailure.MODEL_MISSING, null, true)
            return prepare(KoreanSpeechRecognizer.prepare(assets, phrases, canceled),
                Backend { config -> NativeDetector(Vad(assets, config)) }, now, canceled)
        }

        fun prepare(asr: KoreanSpeechPreparation, backend: Backend, now: () -> Long,
            canceled: () -> Boolean): Preparation {
            val recognizer = asr.owner ?: return Preparation(null, asr.failure, asr.loadMs,
                asr.recognizerCleanupConfirmed)
            val start = now()
            fun elapsed() = (asr.loadMs ?: 0L) + (now() - start)
            var endpoint: Detector? = null
            var guard: Detector? = null
            fun abort(failure: KoreanSpeechFailure): Preparation {
                val loadMs = elapsed()
                val guardClean = release(guard)
                val endpointClean = release(endpoint)
                val cleanup = recognizer.close()
                // 생성 도중 throw한 객체는 주소를 받지 못했다. 나머지를 모두 닫아도 정리 불명이다.
                val clean = failure != KoreanSpeechFailure.LOAD_FAILED && guardClean && endpointClean &&
                    cleanup.streamCleanupConfirmed && cleanup.recognizerCleanupConfirmed
                return Preparation(null, failure, loadMs, clean)
            }
            try {
                if (!canceled()) endpoint = backend.load(config(0.640f))
                if (endpoint != null && !canceled()) guard = backend.load(config(0.224f))
            } catch (_: Exception) {
                return abort(KoreanSpeechFailure.LOAD_FAILED)
            } catch (_: LinkageError) {
                return abort(KoreanSpeechFailure.LOAD_FAILED)
            }
            if (endpoint == null || guard == null || canceled()) return abort(KoreanSpeechFailure.CANCELED)
            return Preparation(ProductVoiceModels(recognizer, endpoint, guard, now), null, elapsed(), false)
        }

        private fun release(detector: Detector?): Boolean = try {
            detector?.release()
            true
        } catch (_: Exception) {
            false
        } catch (_: LinkageError) {
            false
        }

        private fun config(silence: Float) = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = MODEL, threshold = 0.50f,
                windowSize = ProductUtteranceBuffer.WINDOW, minSpeechDuration = 0.096f,
                minSilenceDuration = silence, maxSpeechDuration = 12f,
            ),
            sampleRate = ProductUtteranceBuffer.RATE, numThreads = 1, provider = "cpu",
        )
    }
}
