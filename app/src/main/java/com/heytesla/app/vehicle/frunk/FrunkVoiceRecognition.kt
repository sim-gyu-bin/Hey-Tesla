package com.heytesla.app.vehicle.frunk

import com.heytesla.app.logging.FieldJson
import com.heytesla.app.speech.SpeechCommandPhrases
import com.heytesla.app.speech.SpeechTrialPhrases
import com.heytesla.app.speech.SpeechCommandPhraseSet

/** 실행 정책과 분리된 실차 시험 로그 전용 값. 저장 직전에도 다시 정제한다. */
data class FrunkVoiceRecognitionCandidate(
    val text: String,
    val confidence: Float?,
    val masked: Boolean = false,
    val truncated: Boolean = false,
)

data class FrunkVoiceRecognitionResult(
    val candidates: List<FrunkVoiceRecognitionCandidate>,
    val accepted: Boolean,
    val reason: String?,
    val candidatesTruncated: Boolean = false,
)

/** 명시 동의로 시작한 실차 세션의 유효 최종 callback에서만 사용한다. 일반 STT용이 아니다. */
internal object FrunkVoiceRecognition {
    const val EVENT = "FRUNK_VOICE_RECOGNITION_RESULT"
    const val MAX_CANDIDATES = 3
    const val MAX_TEXT_LENGTH = 160
    const val MASK = "[마스킹]"

    // 공백 단위 전체 토큰만 비교한다. 접미사·숫자·식별자·구두점이 붙으면 토큰 전체를 가린다.
    // 붙여 말한 문장도 아래에 명시한 고정 시험 문법만 보존하며 부분문자열을 추출하지 않는다.
    // "열어 줘"처럼 띄어 쓴 결과와 실측 오인식 변형(해이·페이·브렁크·프랑크)은 진단용으로만 보존하며 채택하지 않는다.
    private val vocabulary = buildSet {
        // 이전 버전 로그도 같은 고정 어휘로 읽는다. 사용자 지정 문장은 계속 전부 마스킹한다.
        addAll(SpeechTrialPhrases.displayWakeWord.split(' '))
        addAll(SpeechCommandPhrases.displayCommand.split(' '))
        add(SpeechTrialPhrases.normalizedWakeWord)
        add(SpeechCommandPhrases.normalizedCommand)
        add(SpeechTrialPhrases.normalizedSentence)
        addAll(listOf(
            "열어", "줘", "해이", "페이", "브렁크", "프랑크",
            "취소", "취소해", "취소해줘", "아니", "아니야", "안", "안돼", "말고",
            "하지", "마", "하지마", "열지", "열지마", "마세요", "열지마세요", "열지말아줘", "트렁크",
        ))
        for (command in listOf("프렁크열지마", "트렁크열어줘")) {
            add(command)
            add(SpeechTrialPhrases.normalizedWakeWord + command)
        }
    }
    private val reasons = setOf(
        "FRUNK_VOICE_SOURCE_BLOCKED", "FRUNK_VOICE_GRAMMAR_BLOCKED", "FRUNK_VOICE_CANCELED",
        "FRUNK_VOICE_CONFIDENCE_BLOCKED", "FRUNK_VOICE_EXPIRED", "FRUNK_VOICE_FINAL_REQUIRED",
        "FRUNK_VOICE_READINESS_LOST", "FRUNK_VOICE_RECOGNITION_FAILED", "FRUNK_VOICE_CLEANUP_FAILED",
    )

    fun capture(candidates: List<String>?, scores: FloatArray?, accepted: Boolean,
        reason: String?, phrases: SpeechCommandPhraseSet = SpeechCommandPhrases): FrunkVoiceRecognitionResult = FrunkVoiceRecognitionResult(
        candidates = List(minOf(candidates?.size ?: 0, MAX_CANDIDATES)) { index ->
            val text = candidates!![index]
            val score = scores?.getOrNull(index)
            // 사용자 지정 회차는 기본 허용 어휘와 우연히 겹쳐도 전체 후보를 가린다.
            if (phrases == SpeechCommandPhrases) sanitize(FrunkVoiceRecognitionCandidate(text, score))
            else FrunkVoiceRecognitionCandidate(MASK, score?.takeIf { it.isFinite() && it in 0f..1f },
                masked = true, truncated = text.length > MAX_TEXT_LENGTH)
        },
        accepted = accepted,
        reason = reason?.takeIf { it in reasons },
        candidatesTruncated = (candidates?.size ?: 0) > MAX_CANDIDATES,
    )

    /** 호출자의 flags를 신뢰하지 않고, 원문을 직접 받아도 저장 경계에서 전체 토큰을 검사한다. */
    private fun sanitize(candidate: FrunkVoiceRecognitionCandidate): FrunkVoiceRecognitionCandidate {
        val confidence = candidate.confidence?.takeIf { it.isFinite() && it in 0f..1f }
        val text = candidate.text
        if (text.length > MAX_TEXT_LENGTH) {
            // 앞부분만 자르면 긴 식별자 안의 허용 어휘가 노출되므로 문장 전체를 가린다.
            return candidate.copy(text = MASK, confidence = confidence, masked = true, truncated = true)
        }
        var masked = candidate.masked
        val safe = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            if (text[index].isWhitespace()) { index++; continue }
            val start = index
            while (index < text.length && !text[index].isWhitespace()) index++
            val token = text.substring(start, index)
            val kept = token in vocabulary
            if (!kept) masked = true
            val replacement = if (kept) token else MASK
            val separator = if (safe.isEmpty()) 0 else 1
            if (safe.length + separator + replacement.length > MAX_TEXT_LENGTH) {
                return candidate.copy(text = MASK, confidence = confidence, masked = true, truncated = true)
            }
            if (separator != 0) safe.append(' ')
            safe.append(replacement)
        }
        return candidate.copy(text = safe.toString(), confidence = confidence, masked = masked)
    }

    /** FieldJson의 영속화 전용이다. 전용 이벤트 외의 첨부 차단은 FieldJson이 담당한다. */
    fun encode(result: FrunkVoiceRecognitionResult): String = buildString(1024) {
        append("{\"candidates\":[")
        for (index in 0 until minOf(result.candidates.size, MAX_CANDIDATES)) {
            if (index != 0) append(',')
            val safe = sanitize(result.candidates[index])
            append("{\"text\":").append(FieldJson.quote(safe.text))
            append(",\"confidence\":").append(safe.confidence?.toString() ?: "null")
            append(",\"masked\":").append(safe.masked)
            append(",\"truncated\":").append(safe.truncated).append('}')
        }
        append("],\"candidatesTruncated\":").append(result.candidatesTruncated || result.candidates.size > MAX_CANDIDATES)
        append(",\"policy\":{\"accepted\":").append(result.accepted)
        append(",\"reason\":").append(result.reason?.takeIf { it in reasons }?.let { FieldJson.quote(it) } ?: "null")
        append("}}")
    }
}
