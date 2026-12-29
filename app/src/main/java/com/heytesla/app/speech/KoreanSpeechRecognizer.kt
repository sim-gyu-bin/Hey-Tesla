package com.heytesla.app.speech

import android.content.Context
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineStream
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

/**
 * sherpa-onnx 그림자 인식 한 회차. 차량 제어·명령 판정에 쓰지 않는다.
 * [text]는 화면 RAM 표시 전용이며 로그·요약·이벤트·파일에 넣지 않는다.
 */
internal data class ShadowTranscript(
    val text: String?,
    val failure: String?,
    val loadMs: Long?,
    val decodeMs: Long?,
    /** 정규화 원문이 기대 문장과 같은지. 원문이 비었으면 null. */
    val matched: Boolean? = null,
    val decision: SpeechCommandDecision? = null,
) {
    /** 원문을 Android 결과와 같은 정규화·문법 판정에 넣은 비교값. 비었거나 너무 긴 원문은 판정하지 않는다. */
    fun judged(phrases: SpeechCommandPhraseSet): ShadowTranscript {
        val normalized = text?.let(SpeechCommandParser::normalize).orEmpty()
        if (normalized.isEmpty()) return this
        return copy(
            matched = normalized == phrases.normalizedSentence,
            decision = normalized.takeIf { it.length <= SpeechCommandParser.MAX_NORMALIZED_LENGTH }
                ?.let { SpeechCommandParser.decideNormalized(it, phrases) },
        )
    }
}

internal enum class KoreanSpeechFailure {
    INVALID_PCM, MODEL_MISSING, LOAD_FAILED, DECODE_FAILED, CANCELED, CLEANUP_FAILED,
}

/** 원문은 호출자의 RAM에서만 사용한다. 완료·정리는 JNI 호출과 두 자원 해제의 실제 관측이다. */
internal data class KoreanSpeechResult(
    val text: String?,
    val failure: KoreanSpeechFailure?,
    val loadMs: Long?,
    val decodeMs: Long?,
    val consumedBytes: Int,
    val decodeCompleted: Boolean,
    val cleanupConfirmed: Boolean,
) {
    fun shadowTranscript() = ShadowTranscript(text, failure?.let { "SHADOW_${it.name}" }, loadMs, decodeMs)
}

/**
 * 제품·비교진단이 공유하는 한국어 오프라인 zipformer(KsponSpeech) 인식기.
 * 제품은 한 활성 lease 안에서만 prepared owner를 재사용한다. standalone decode는 매번 완전히 닫는다.
 */
internal object KoreanSpeechRecognizer {
    private const val DIR = "zipformer-ko"
    private const val ENCODER = "encoder-epoch-99-avg-1.int8.onnx"
    private const val DECODER = "decoder-epoch-99-avg-1.int8.onnx"
    private const val JOINER = "joiner-epoch-99-avg-1.int8.onnx"
    private const val TOKENS = "tokens.txt"
    private const val BPE_VOCAB = "bpe.vocab"
    private const val SAMPLE_RATE = 16_000
    private val files = mapOf(
        ENCODER to 70_784_728L, DECODER to 2_844_692L, JOINER to 2_581_421L,
        TOKENS to 60_246L, BPE_VOCAB to 132_232L,
    )

    /** 모델·stream의 실제 생성/해제를 관측하는 공통 JNI 주입 경계. */
    interface Backend {
        fun modelsAvailable(): Boolean
        fun load(): Recognizer
    }

    interface Recognizer {
        fun createStream(hotwords: String): Stream
        fun decode(stream: Stream)
        fun text(stream: Stream): String
        fun release()
    }

    interface Stream {
        fun accept(samples: FloatArray, sampleRate: Int)
        fun release()
    }

    /**
     * PCM16 LE mono 16 kHz [pcm]의 앞 [size] 바이트를 인식한다. Main 밖에서 호출한다.
     * 취소는 native를 강제 중단하지 않는다. JNI 반환과 정리를 기다린 뒤 원문을 폐기한다.
     */
    fun decode(
        context: Context,
        pcm: ByteArray,
        size: Int,
        phrases: SpeechCommandPhraseSet,
        canceled: () -> Boolean = { false },
    ): KoreanSpeechResult = decode(pcm, size, AssetBackend(context), SystemClock::elapsedRealtime, phrases, canceled)

    fun decode(
        pcm: ByteArray,
        size: Int,
        backend: Backend,
        now: () -> Long,
        phrases: SpeechCommandPhraseSet = SpeechCommandPhrases,
        canceled: () -> Boolean = { false },
    ): KoreanSpeechResult {
        if (size <= 0 || size > pcm.size || size % 2 != 0) {
            return KoreanSpeechResult(null, KoreanSpeechFailure.INVALID_PCM, null, null, 0, false, true)
        }
        val preparation = prepare(backend, now, phrases, canceled)
        val owner = preparation.owner ?: return KoreanSpeechResult(
            null, preparation.failure, preparation.loadMs, null, 0, false,
            preparation.recognizerCleanupConfirmed,
        )
        lateinit var cleanup: KoreanSpeechCleanup
        val result = try {
            owner.decode(pcm, size, canceled)
        } finally {
            cleanup = owner.close()
        }
        val clean = cleanup.streamCleanupConfirmed && cleanup.recognizerCleanupConfirmed
        val failure = when {
            canceled() -> KoreanSpeechFailure.CANCELED
            result.failure != null -> result.failure
            !clean -> KoreanSpeechFailure.CLEANUP_FAILED
            else -> null
        }
        return KoreanSpeechResult(
            text = result.text.takeIf { failure == null && clean },
            failure = failure,
            loadMs = preparation.loadMs,
            decodeMs = result.decodeMs,
            consumedBytes = result.consumedBytes,
            decodeCompleted = result.decodeCompleted,
            cleanupConfirmed = clean,
        )
    }

    /** Main 밖에서 준비한다. 생성 중 취소도 실제 JNI 반환·해제까지 기다린다. */
    fun prepare(
        context: Context,
        phrases: SpeechCommandPhraseSet,
        canceled: () -> Boolean = { false },
    ): KoreanSpeechPreparation = prepare(AssetBackend(context), SystemClock::elapsedRealtime, phrases, canceled)

    fun prepare(
        backend: Backend,
        now: () -> Long,
        phrases: SpeechCommandPhraseSet = SpeechCommandPhrases,
        canceled: () -> Boolean = { false },
    ): KoreanSpeechPreparation {
        if (canceled()) return KoreanSpeechPreparation(null, KoreanSpeechFailure.CANCELED, null, true)
        val started = now()
        val present = try {
            backend.modelsAvailable()
        } catch (_: Exception) {
            false
        } catch (_: LinkageError) {
            false
        }
        if (!present) return KoreanSpeechPreparation(null, KoreanSpeechFailure.MODEL_MISSING, null, true)
        if (canceled()) return KoreanSpeechPreparation(null, KoreanSpeechFailure.CANCELED, null, true)
        val recognizer = try {
            backend.load()
        } catch (_: Exception) {
            return KoreanSpeechPreparation(null, KoreanSpeechFailure.LOAD_FAILED, now() - started, false)
        } catch (_: LinkageError) {
            return KoreanSpeechPreparation(null, KoreanSpeechFailure.LOAD_FAILED, now() - started, false)
        }
        val loadMs = now() - started
        val owner = PreparedKoreanSpeechRecognizer(recognizer, now, phrases)
        if (canceled()) {
            val cleanup = owner.close()
            return KoreanSpeechPreparation(null, KoreanSpeechFailure.CANCELED, loadMs,
                cleanup.recognizerCleanupConfirmed)
        }
        return KoreanSpeechPreparation(owner, null, loadMs, false)
    }

    class AssetBackend(private val context: Context) : Backend {
        private var directory: File? = null

        override fun modelsAvailable(): Boolean {
            val assets = context.assets
            if (!assets.list(DIR).orEmpty().toSet().containsAll(files.keys)) return false
            directory = unpack({ context.noBackupFilesDir }, files) { assets.open("$DIR/$it") }
            return true
        }

        override fun load(): Recognizer {
            val dir = directory
            // JNI 생성 실패는 소유권 불명이다. 두 번째 생성은 시도하지 않는다.
            return NativeRecognizer(if (dir == null) OfflineRecognizer(context.assets, config())
                else OfflineRecognizer(null, config(dir.absolutePath)))
        }
    }

    /** 같은 버전의 모델은 불변이다. 부분 파일을 JNI에 넘기지 않고 완료 마커를 마지막에 게시한다. */
    @Synchronized internal fun unpack(root: () -> File, sizes: Map<String, Long>,
        open: (String) -> InputStream): File? {
        try {
            val dir = File(root(), "sherpa-zipformer-ko-v1")
            if (!dir.isDirectory && !dir.mkdirs()) return null
            val marker = File(dir, ".complete")
            fun valid(file: File, size: Long) = file.isFile && file.length() == size
            fun matches() = sizes.all { (name, size) -> valid(File(dir, name), size) }
            if (valid(marker, 1L) && matches()) return dir
            for ((name, size) in sizes) {
                val target = File(dir, name)
                // 중단 전 검증·게시한 인코더를 다시 복사할 추가 공간이 필요하지 않도록 이어서 전개한다.
                if (valid(target, size)) continue
                val part = File(dir, "$name.part")
                part.outputStream().use { output ->
                    var published = false
                    try {
                        val copied = open(name).use { it.copyTo(output, 64 * 1024) }
                        if (copied != size) return null
                        output.fd.sync()
                        Files.move(part.toPath(), target.toPath(), ATOMIC_MOVE)
                        published = true
                    } finally {
                        // 이번에 열어 쓴 임시 파일만 반환한다. 게시된 파일이나 다른 앱 데이터는 건드리지 않는다.
                        if (!published) output.channel.truncate(0)
                    }
                }
            }
            if (!matches()) return null
            val staging = File(dir, ".complete.part")
            staging.outputStream().use { it.write(1); it.fd.sync() }
            Files.move(staging.toPath(), marker.toPath(), ATOMIC_MOVE)
            return dir
        } catch (_: IOException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
    }

    private class NativeRecognizer(private val recognizer: OfflineRecognizer) : Recognizer {
        override fun createStream(hotwords: String): Stream = NativeStream(recognizer.createStream(hotwords))
        override fun decode(stream: Stream) = recognizer.decode((stream as NativeStream).stream)
        override fun text(stream: Stream): String = recognizer.getResult((stream as NativeStream).stream).text
        override fun release() = recognizer.release()
    }

    private class NativeStream(val stream: OfflineStream) : Stream {
        override fun accept(samples: FloatArray, sampleRate: Int) = stream.acceptWaveform(samples, sampleRate)
        override fun release() = stream.release()
    }

    internal fun config(directory: String = DIR) = OfflineRecognizerConfig(
        featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0f),
        modelConfig = OfflineModelConfig(
            transducer = OfflineTransducerModelConfig(
                encoder = "$directory/$ENCODER",
                decoder = "$directory/$DECODER",
                joiner = "$directory/$JOINER",
            ),
            tokens = "$directory/$TOKENS",
            numThreads = 4,
            provider = "cpu",
            modelType = "transducer",
            modelingUnit = "bpe",
            bpeVocab = "$directory/$BPE_VOCAB",
        ),
        decodingMethod = "modified_beam_search",
        maxActivePaths = 64,
        hotwordsScore = 3.0f,
        blankPenalty = 0f,
    )
}
