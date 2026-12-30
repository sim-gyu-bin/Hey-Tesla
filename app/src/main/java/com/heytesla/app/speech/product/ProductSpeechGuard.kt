package com.heytesla.app.speech.product

import com.heytesla.app.speech.product.ProductUtteranceBuffer.Companion.BYTES_PER_SECOND
import com.heytesla.app.speech.product.ProductUtteranceBuffer.Companion.WINDOW
import kotlin.math.sqrt

/** 인식 구간 [0, endpoint)과 두 후행 검사 구간의 길이는 서로 다르다. 모두 PCM 바이트 단위. */
internal class ProductSpeechGuard(pcm: ByteArray, private val endpoint: Int) {
    private val relativeEnd = endpoint + 8192 * 2 // 512ms
    private val absoluteEnd: Int
    private val threshold: Double
    val requiredBytes: Int
    val voicedBytes: Int
    val silenceBytesAtEnd: Int

    init {
        var last = 0
        var voiced = 0
        val levels = DoubleArray((endpoint + FRAME - 1) / FRAME) { i ->
            val start = i * FRAME
            val level = rms(pcm, start, endpoint)
            if (level >= ABSOLUTE) {
                last = start + FRAME
                voiced += minOf(FRAME, endpoint - start)
            }
            level
        }
        voicedBytes = voiced
        silenceBytesAtEnd = (endpoint - last).coerceAtLeast(0)
        // 마지막 강한 프레임 끝 또는 1차 무음 시작 중 더 늦은 시각부터 실제 1초를 확보한다.
        absoluteEnd = maxOf(last, endpoint - BYTES_PER_SECOND * 640 / 1000) + BYTES_PER_SECOND
        requiredBytes = maxOf(relativeEnd, absoluteEnd)
        levels.sort()
        val rank = levels.lastIndex * 0.9
        val lower = rank.toInt()
        val p90 = levels[lower] + (levels[minOf(lower + 1, levels.lastIndex)] - levels[lower]) * (rank - lower)
        threshold = maxOf(200.0, p90 * 0.25)
    }

    /** 전체 Live 전사 전용. 강한 끝단은 차단하고 약한 잔향은 음성이 이어지는지 따로 확인한다. */
    fun tailQuiet(pcm: ByteArray, vad: ProductVad, window: FloatArray): Boolean {
        var checkSpeech = false
        for (start in requiredBytes - 3 * FRAME until requiredBytes step FRAME) {
            val level = rms(pcm, start, requiredBytes)
            if (level >= ABSOLUTE) return false
            if (level >= 200.0) checkSpeech = true
        }
        if (!checkSpeech) return true

        // rejection은 중간에 반환할 수 있다. 마이크 종료 후 새 상태에서 마지막 1.024초를
        // 실제 끝에 맞춰 재검사한다. 마지막 두 창(64ms)의 발화는 잘린 취소어일 수 있다.
        vad.reset()
        val stride = WINDOW * 2
        val first = requiredBytes - minOf(32, requiredBytes / stride) * stride
        for (offset in first until requiredBytes step stride) {
            ProductUtteranceBuffer.readWindow(pcm, offset, window, 0, WINDOW)
            if (vad.secondary(window) && offset >= requiredBytes - 2 * stride) return false
        }
        return true
    }

    /** 로컬 모델이 독립적인 취소어를 생략할 수 있다. 짧은 숨 고름과 달리,
     * 224ms 종료 후 320ms 이상 떨어진 별도 발화 또는 endpoint 뒤 음성은 백업하지 않는다. */
    fun localBackupSafe(pcm: ByteArray, vad: ProductVad, window: FloatArray): Boolean {
        vad.reset()
        val stride = WINDOW * 2
        var lastSpeech = -1
        for (offset in 0..requiredBytes - stride step stride) {
            ProductUtteranceBuffer.readWindow(pcm, offset, window, 0, WINDOW)
            if (!vad.secondary(window)) continue
            if (offset >= endpoint || (lastSpeech >= 0 && offset - lastSpeech >= 10 * stride)) return false
            lastSpeech = offset + stride
        }
        return lastSpeech >= 0
    }

    fun rejection(pcm: ByteArray, vad: ProductVad, window: FloatArray): ProductVoiceGuardReason? {
        // 상대 레벨은 첫 표본, 절대 레벨은 endpoint에 맞춰 각각 20ms씩 자른다.
        var run = 0
        var previousEnd = -1
        for (start in 0 until relativeEnd step FRAME) {
            if (rms(pcm, start, relativeEnd) < threshold) {
                run = 0
                continue
            }
            run++
            if (run < 3) continue
            if (start >= endpoint) return ProductVoiceGuardReason.TRAILING_RELATIVE_LEVEL
            if (run == 3 && previousEnd >= 0 && start - 2 * FRAME - previousEnd >= 12 * FRAME) {
                return ProductVoiceGuardReason.INTERNAL_GAP
            }
            previousEnd = start + FRAME
        }
        for (start in endpoint until absoluteEnd step FRAME) {
            if (rms(pcm, start, absoluteEnd) >= ABSOLUTE) return ProductVoiceGuardReason.TRAILING_ABSOLUTE_LEVEL
        }
        // 224ms 종료 기준의 독립 Silero. 마지막 불완전 창에 가짜 무음을 덧붙이지 않는다.
        var active = false
        var seen = false
        for (offset in 0..absoluteEnd - WINDOW * 2 step WINDOW * 2) {
            ProductUtteranceBuffer.readWindow(pcm, offset, window, 0, WINDOW)
            val speech = vad.secondary(window)
            if (speech && !active) {
                if (seen) return ProductVoiceGuardReason.SECONDARY_MULTIPLE_REGIONS
                seen = true
            }
            active = speech
        }
        return if (seen) null else ProductVoiceGuardReason.SECONDARY_NO_SPEECH
    }

    private companion object {
        const val FRAME = 320 * 2
        const val ABSOLUTE = 1000

        // 마지막 부분 프레임은 분모를 그대로 둔다. 실제 VAD 입력에는 패딩하지 않는다.
        fun rms(pcm: ByteArray, start: Int, end: Int): Double {
            var sum = 0L
            for (i in start until minOf(start + FRAME, end) step 2) {
                val value = ProductUtteranceBuffer.sample(pcm, i)
                sum += value.toLong() * value
            }
            return sqrt(sum.toDouble() / (FRAME / 2))
        }
    }
}
