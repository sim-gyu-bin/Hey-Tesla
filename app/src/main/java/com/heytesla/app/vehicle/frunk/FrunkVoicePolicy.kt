package com.heytesla.app.vehicle.frunk

import com.heytesla.app.speech.SpeechCommandDecision
import com.heytesla.app.speech.SpeechCommandParser
import com.heytesla.app.speech.SpeechCommandPhrases
import com.heytesla.app.speech.SpeechCommandPhraseSet
import com.heytesla.app.speech.SpeechTrialMode

/** 실차 시험의 보수적 로컬 정책. 엔진·화자 인증 정확도를 검증한 임계값이 아니다. */
internal class FrunkVoicePolicy(
    private val deadline: Long,
    private val startedAtElapsedMs: Long,
    private val phrases: SpeechCommandPhraseSet = SpeechCommandPhrases,
) {
    enum class Phase { COMMAND, ACCEPTED, DISPATCHED, STOPPED }
    var phase = Phase.COMMAND
        private set
    var reason: String? = null
        private set
    var commandAcceptedAtElapsedMs: Long? = null
        private set
    /** 채택 후보의 실제 점수. 엔진이 점수를 주지 않았으면(0.0·-1·없음) null이다. */
    var acceptedConfidence: Float? = null
        private set

    /**
     * 최종 STT 후보 중 하나라도 전체 문법과 정확히 같으면 채택한다. 어느 후보든 취소어가 있으면 먼저 멈춘다.
     * 제품 로컬 모델은 후보 하나·점수 미제공이며, 실제 점수가 제공되면 [MIN_CONFIDENCE] 이상이어야 한다.
     */
    fun command(now: Long, source: SpeechTrialMode, final: Boolean,
        candidates: List<String>?, confidence: FloatArray?): Boolean {
        if (phase != Phase.COMMAND) return false
        if (!validTime(now)) return false
        if (source != SpeechTrialMode.DIRECT_MIC) return reject("FRUNK_VOICE_SOURCE_BLOCKED")
        if (!final) return false
        if (candidates.isNullOrEmpty()) return reject("FRUNK_VOICE_GRAMMAR_BLOCKED")
        // 전체 허용 문법만 비교한다. 공백·구두점 외의 부정·추가어는 제거하지 않는다.
        val normalized = candidates.map(SpeechCommandParser::normalize)
        if (normalized.any(::containsCancellation)) return reject("FRUNK_VOICE_CANCELED")
        if (normalized.any(SpeechCommandParser::containsForbidden)) return reject("FRUNK_VOICE_GRAMMAR_BLOCKED")
        val index = normalized.indices.firstOrNull {
            SpeechCommandParser.decideNormalized(normalized[it], phrases) == SpeechCommandDecision.FRUNK_OPEN_CANDIDATE
        } ?: return reject("FRUNK_VOICE_GRAMMAR_BLOCKED")
        val score = if (confidence != null && scoresAvailable(confidence)) {
            if (confidence.size != candidates.size) return reject("FRUNK_VOICE_CONFIDENCE_BLOCKED")
            confidence[index].takeIf { it.isFinite() && it in MIN_CONFIDENCE..1f }
                ?: return reject("FRUNK_VOICE_CONFIDENCE_BLOCKED")
        } else null
        acceptedConfidence = score
        commandAcceptedAtElapsedMs = now
        phase = Phase.ACCEPTED
        return true
    }


    /** 마이크·인식기·pipe 정상 정리와 마지막 게이트 검사 뒤, core 호출 전에 한 번만 소진한다. */
    fun takeForDispatch(now: Long, inputReleased: Boolean, cleanupConfirmed: Boolean?): Boolean {
        if (phase != Phase.ACCEPTED) return false
        if (!inputReleased || cleanupConfirmed != true) return reject("FRUNK_VOICE_CLEANUP_FAILED")
        if (!validTime(now)) return false
        phase = Phase.DISPATCHED
        return true
    }

    fun validTime(now: Long): Boolean {
        if (phase == Phase.STOPPED || phase == Phase.DISPATCHED) return false
        if (now < startedAtElapsedMs || now >= deadline ||
            (phase == Phase.COMMAND && now - startedAtElapsedMs >= COMMAND_MS) ||
            (phase == Phase.ACCEPTED && commandAcceptedAtElapsedMs?.let {
                now < it || now - it >= HANDOFF_MS
            } != false)
        ) return reject("FRUNK_VOICE_EXPIRED")
        return true
    }

    fun cancel(code: String = "FRUNK_VOICE_CANCELED") {
        if (phase != Phase.DISPATCHED && phase != Phase.STOPPED) reject(code)
    }

    private fun reject(code: String): Boolean {
        phase = Phase.STOPPED
        reason = code
        return false
    }

    companion object {
        const val MIN_CONFIDENCE = 0.85f
        const val COMMAND_MS = 10_000L
        const val HANDOFF_MS = 5_000L
        private val CANCEL_WORDS = listOf("취소", "열지마")
        fun containsCancellation(normalized: String) = CANCEL_WORDS.any(normalized::contains)

        /** CONFIDENCE_SCORES는 선택 값이며 미제공은 -1, 이 기기 온디바이스 엔진은 항상 0.0을 준다. 양수 유한값만 실제 점수로 본다. */
        fun scoresAvailable(scores: FloatArray?): Boolean = scores != null && scores.any { it.isFinite() && it > 0f }
    }
}
