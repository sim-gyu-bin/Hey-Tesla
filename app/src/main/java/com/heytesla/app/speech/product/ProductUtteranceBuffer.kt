package com.heytesla.app.speech.product

import com.heytesla.app.vehicle.frunk.FrunkVoicePolicy

/** PCM16 LE. 1차 endpoint에서 인식 범위를 고정하고 별도 후행 관측이 끝날 때까지 수집한다. */
internal class ProductUtteranceBuffer(private val vad: ProductVad) {
    enum class Status { WAITING, CAPTURING, OBSERVED, COMPLETE, REJECTED, TRUNCATED, CLOCK_REVERSED }

    private val prefix = ByteArray(BYTES_PER_SECOND * 400 / 1000)
    private var prefixBytes = 0
    private var prefixNext = 0
    private val window = FloatArray(WINDOW)
    private var samples = 0
    // 고정 Silero v4는 첫 후보 창 + 96ms(32ms × 3) 뒤에 확정한다. 빈 read도 기한에 포함한다.
    private val windowStarts = LongArray(4)
    private var nextStart = 0
    private var starts = 0
    private var lastTime = -1L
    private var observedBytes = 0
    private var guard: ProductSpeechGuard? = null
    var pcm: ByteArray? = null
        private set
    var bytes = 0
        private set
    val voicedBytes: Int? get() = guard?.voicedBytes
    val silenceBytesAtEnd: Int? get() = guard?.silenceBytesAtEnd
    var startedAt: Long? = null
        private set
    var status = Status.WAITING
        private set
    var guardReason: ProductVoiceGuardReason? = null
        private set

    fun checkTime(now: Long): Status {
        if (status != Status.WAITING && status != Status.CAPTURING) return status
        if (now < 0 || now < lastTime) return discard(Status.CLOCK_REVERSED)
        lastTime = now
        val start = startedAt
        if (start != null && now - start >= FrunkVoicePolicy.COMMAND_MS) return discard(Status.TRUNCATED)
        return status
    }

    fun append(chunk: ByteArray, count: Int, now: Long, offset: Int = 0): Status {
        require(count in 0..CHUNK_BYTES && count % 2 == 0 && offset in 0..chunk.size - count)
        checkTime(now)
        var index = offset
        val end = offset + count
        while (index < end && (status == Status.WAITING || status == Status.CAPTURING)) {
            val tail = guard
            if (tail != null) {
                val n = minOf(end - index, tail.requiredBytes - observedBytes)
                chunk.copyInto(requireNotNull(pcm), observedBytes, index, index + n)
                observedBytes += n
                if (observedBytes == tail.requiredBytes) status = Status.OBSERVED
                break
            }
            if (samples == 0 && status == Status.WAITING) {
                if (starts == 0) vad.reset()
                windowStarts[nextStart] = (now - (end - index) * 1000L / BYTES_PER_SECOND).coerceAtLeast(0)
                nextStart = (nextStart + 1) % windowStarts.size
                starts = minOf(starts + 1, windowStarts.size)
            }
            val n = minOf(end - index, (WINDOW - samples) * 2)
            if (status == Status.WAITING) {
                val first = minOf(n, prefix.size - prefixNext)
                chunk.copyInto(prefix, prefixNext, index, index + first)
                chunk.copyInto(prefix, 0, index + first, index + n)
                prefixNext = (prefixNext + n) % prefix.size
                prefixBytes = minOf(prefix.size, prefixBytes + n)
            } else {
                if (bytes + n >= MAX_BYTES) return discard(Status.TRUNCATED)
                chunk.copyInto(requireNotNull(pcm), bytes, index, index + n)
                bytes += n
            }
            readWindow(chunk, index, window, samples, n / 2)
            samples += n / 2
            index += n
            if (samples != WINDOW) continue
            samples = 0
            when (vad.primary(window)) {
                ProductVad.State.QUIET -> Unit
                ProductVad.State.SPEECH -> if (status == Status.WAITING) {
                    startedAt = windowStarts[if (starts < windowStarts.size) 0 else nextStart]
                    bytes = prefixBytes
                    if (checkTime(now) == Status.TRUNCATED) return status
                    val target = ByteArray(MAX_BYTES)
                    val from = if (prefixBytes == prefix.size) prefixNext else 0
                    val first = minOf(prefixBytes, prefix.size - from)
                    prefix.copyInto(target, 0, from, from + first)
                    prefix.copyInto(target, first, 0, prefixBytes - first)
                    prefix.fill(0)
                    pcm = target
                    status = Status.CAPTURING
                }
                ProductVad.State.END -> {
                    val safety = ProductSpeechGuard(requireNotNull(pcm), bytes)
                    if (safety.requiredBytes >= MAX_BYTES) return discard(Status.TRUNCATED)
                    observedBytes = bytes
                    guard = safety
                }
            }
        }
        return status
    }

    /** 실제 입력 부족(EOF 포함)은 거절한다. 앱에서는 AudioRecord 해제 확인 후에만 호출한다. */
    fun verify(): Boolean = verify(forLive = false) {}

    private var backupWindow = false
    private var retainForReview = false

    /** commit 뒤 연결이 끊겨도 같은 턴의 전체 PCM만 빌려준다. 기한·예외·취소 모두 소거한다. */
    suspend fun <T> withBackupWindow(owner: ProductVad, block: suspend () -> T): T {
        check(owner === vad && status == Status.OBSERVED && !retainForReview)
        retainForReview = true
        try {
            return block()
        } finally {
            retainForReview = false
            backupWindow = false
            if (status == Status.REJECTED) discard(Status.REJECTED)
        }
    }

    /** 연결 대기 중에도 이 턴만 PCM을 소유한다. 반환·취소·예외 시 백업 허용 구간 밖의 PCM은 소거한다. */
    suspend fun verifyForLive(owner: ProductVad, sendFull: suspend (tailQuiet: Boolean) -> Unit): Boolean {
        check(owner === vad && status == Status.OBSERVED)
        return verify(forLive = true) { sendFull(it) }
    }

    private inline fun verify(forLive: Boolean, sendFull: (Boolean) -> Unit): Boolean {
        when (status) {
            Status.OBSERVED -> {
                guardReason = requireNotNull(guard).rejection(requireNotNull(pcm), vad, window)
                if (guardReason == null) {
                    status = Status.COMPLETE
                } else {
                    status = Status.REJECTED
                    try {
                        if (forLive && guardReason != ProductVoiceGuardReason.TAIL_OBSERVATION_INCOMPLETE) {
                            bytes = observedBytes
                            val quiet = requireNotNull(guard).tailQuiet(requireNotNull(pcm), vad, window)
                            backupWindow = quiet && (guardReason == ProductVoiceGuardReason.INTERNAL_GAP ||
                                guardReason == ProductVoiceGuardReason.TRAILING_RELATIVE_LEVEL)
                            sendFull(quiet)
                        }
                    } finally {
                        if (!retainForReview || !backupWindow) {
                            backupWindow = false
                            discard(Status.REJECTED)
                        }
                    }
                }
            }
            Status.WAITING, Status.CAPTURING -> {
                if (guard != null) guardReason = ProductVoiceGuardReason.TAIL_OBSERVATION_INCOMPLETE
                discard(Status.REJECTED)
            }
            else -> Unit
        }
        return status == Status.COMPLETE && pcm != null
    }

    fun verifiedBy(owner: ProductVad) = status == Status.COMPLETE && pcm != null && owner === vad

    fun allowsBackup(owner: ProductVad) = backupWindow && owner === vad && pcm != null

    fun checkBackupSpeech(owner: ProductVad) = allowsBackup(owner) &&
        requireNotNull(guard).localBackupSafe(requireNotNull(pcm), vad, window)

    private fun discard(reason: Status): Status {
        status = reason
        prefix.fill(0)
        window.fill(0f)
        pcm?.fill(0)
        pcm = null
        return status
    }

    fun clear() {
        discard(if (status == Status.WAITING || status == Status.CAPTURING || status == Status.OBSERVED)
            Status.TRUNCATED else status)
        bytes = 0
        guard = null
    }

    companion object {
        const val RATE = 16_000
        const val WINDOW = 512
        const val BYTES_PER_SECOND = RATE * 2
        const val CHUNK_BYTES = 640
        const val MAX_BYTES = 320_000

        fun sample(pcm: ByteArray, i: Int) = (pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 255)

        fun readWindow(pcm: ByteArray, offset: Int, target: FloatArray, start: Int, length: Int) {
            for (i in 0 until length) target[start + i] = sample(pcm, offset + i * 2) / 32768f
        }
    }
}
