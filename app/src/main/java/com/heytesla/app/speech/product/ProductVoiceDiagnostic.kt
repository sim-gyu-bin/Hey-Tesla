package com.heytesla.app.speech.product

private const val GUARD_REASON_PREFIX = "PRODUCT_VOICE_GUARD_"

enum class ProductVoiceGuardReason {
    INTERNAL_GAP,
    TRAILING_RELATIVE_LEVEL,
    TRAILING_ABSOLUTE_LEVEL,
    SECONDARY_MULTIPLE_REGIONS,
    SECONDARY_NO_SPEECH,
    TAIL_OBSERVATION_INCOMPLETE;

    val code = "$GUARD_REASON_PREFIX$name"

    internal companion object {
        fun fromCode(code: String?) = if (hasPrefix(code)) entries.firstOrNull { it.code == code } else null
        fun hasPrefix(code: String?) = code?.startsWith(GUARD_REASON_PREFIX) == true
    }
}

/** 원문·PCM·식별자 없는 제품 음성 관측. 차량·마이크·명령 허가의 근거가 아니다. */
data class ProductVoiceDiagnostic(
    val outcome: String,
    val utteranceBytes: Int? = null,
    val voicedBytes: Int? = null,
    val suppressedOnsets: Int? = null,
    val silenceBytesAtEnd: Int? = null,
    val captureMs: Long? = null,
    val loadMs: Long? = null,
    val decodeMs: Long? = null,
    val cleanupMs: Long? = null,
    val modelReused: Boolean? = null,
    val microphoneReleased: Boolean? = null,
    val streamCleanupConfirmed: Boolean? = null,
    val recognizerCleanupConfirmed: Boolean? = null,
    val guardReason: ProductVoiceGuardReason? = null,
    val engine: VoiceEngine? = null,
    val fullLocalGuard: ProductVoiceGuardReason? = null,
    val peakRms: Int? = null,
    val geminiStatus: GeminiStatus? = null,
) {
    /** 연속 스트림의 비명령 턴은 종료·해제 관측이 아니다. 명령 수락에는 적용하지 않는다. */
    internal val isLiveMismatch: Boolean
        get() = outcome == "GRAMMAR_NO_MATCH" && engine == VoiceEngine.GEMINI_LIVE &&
            geminiStatus == GeminiStatus.GEMINI_READY && captureMs != null &&
            microphoneReleased == false && streamCleanupConfirmed == false && recognizerCleanupConfirmed == false

    internal val recordableGuardReason: ProductVoiceGuardReason?
        get() = guardReason?.takeIf {
            outcome == "FAILURE" && utteranceBytes != null && utteranceBytes in 2..320_000 &&
                utteranceBytes % 2 == 0 && decodeMs == null &&
                microphoneReleased == true && streamCleanupConfirmed == true
        }
}
