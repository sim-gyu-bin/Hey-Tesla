package com.heytesla.app.speech

/**
 * 온디바이스 STT 한 문장에서 뽑은 진단용 명령 판정. **실행 허가가 아니며 실제 차량 전송과 무관하다.**
 *
 * - [WAKE_MISSING]: 문장 시작에 정확한 호출어가 없다(유사 발음·문장 중간 호출어·빈 결과 포함).
 * - [COMMAND_MISSING]: 명령 부분이 비어 있다.
 * - [COMMAND_UNSUPPORTED]: 호출어 뒤에 허용 명령이 아닌 다른 문장·회상·추가글이 있다.
 * - [COMMAND_CANCELED]: 호출어 뒤 문장에 '취소'·'열지마' 부정 표시가 있다.
 * - [FRUNK_OPEN_CANDIDATE]: 정확한 허용 명령 하나뿐이다. 여전히 전송하지 않는 후보다.
 *
 * 이름은 영속 로그 `commandDecision` 키의 allowlist로도 쓰이므로 임의로 바꾸지 않는다.
 */
enum class SpeechCommandDecision {
    WAKE_MISSING, COMMAND_MISSING, COMMAND_UNSUPPORTED, COMMAND_CANCELED, FRUNK_OPEN_CANDIDATE
}

/**
 * 규칙 기반 문장 판정. Android에 의존하지 않는 순수 Kotlin이라 JVM 테스트에서 그대로 돌린다.
 *
 * 짧은 추임새 다음에 설정한 호출어와 프렁크 열기 문법 전체가 있어야 한다.
 * 의문 표시·부정·다른 대상·뒤에 붙은 말은 허용하지 않는다.
 *
 * 판정에는 인식 원문을 담지 않으므로 호출부가 결과를 그대로 영속화해도 원문은 새지 않는다.
 */
internal object SpeechCommandParser {
    /** 정규화 문자 수 상한. 넘으면 부분 채택·보충 없이 판정을 거절한다. */
    const val MAX_NORMALIZED_LENGTH = 128

    private val CANCEL_MARKERS = listOf("취소", "열지마")
    private val forbidden = listOf(
        "아니", "취소", "말고", "열지", "닫", "잠깐", "그만", "안돼", "안되", "마", "트렁크",
        "충전구", "열려", "열렸", "열었", "까", "니", "나요", "는데", "라고", "했", "?", "？",
    )
    private val opening = Regex(
        "(?:프렁크|브렁크|후렁크|프랑크|프렁코)(?:를좀|를|좀|한번)?(?:열어줘요|열어줘|열어주세요|열어주라|열어라|열어|열자)"
    )

    fun containsForbidden(normalized: String) = forbidden.any(normalized::contains)

    /** 공백과 구두점만 제거한다. 글자·숫자는 그대로 두어 유사 발음을 합치지 않는다. */
    fun normalize(text: String): String = text.filterNot {
        it.isWhitespace() || (it != '?' && it != '？' && Character.getType(it) in PUNCTUATION_TYPES)
    }

    /** 한 문장 진단. 상한을 넘으면 `null`(판정 없음)이다. */
    fun decide(sentence: String, phrases: SpeechCommandPhraseSet = SpeechCommandPhrases): SpeechCommandDecision? {
        val normalized = normalize(sentence)
        return if (normalized.length > MAX_NORMALIZED_LENGTH) null else decideNormalized(normalized, phrases)
    }

    /** 이미 [normalize]한 인식 후보 문자열을 판정한다. */
    fun decideNormalized(normalized: String, phrases: SpeechCommandPhraseSet): SpeechCommandDecision {
        val wakeWord = phrases.normalizedWakeWord
        if (normalized.length > MAX_NORMALIZED_LENGTH) return SpeechCommandDecision.COMMAND_UNSUPPORTED
        var missing = SpeechCommandDecision.WAKE_MISSING
        for (offset in 0..minOf(2, normalized.length)) {
            if (offset > 0 && normalized[offset - 1] !in "어아음저자야응") break
            if (!normalized.startsWith(wakeWord, offset)) continue
            val start = offset + wakeWord.length
            if (CANCEL_MARKERS.any { normalized.indexOf(it, start) >= 0 }) return SpeechCommandDecision.COMMAND_CANCELED
            if (start == normalized.length) return SpeechCommandDecision.COMMAND_MISSING
            if (containsForbidden(normalized)) return SpeechCommandDecision.COMMAND_UNSUPPORTED
            if (opening.matches(normalized.substring(start))) return SpeechCommandDecision.FRUNK_OPEN_CANDIDATE
            missing = SpeechCommandDecision.COMMAND_UNSUPPORTED
        }
        return missing
    }

    private val PUNCTUATION_TYPES = setOf(
        Character.CONNECTOR_PUNCTUATION.toInt(), Character.DASH_PUNCTUATION.toInt(),
        Character.START_PUNCTUATION.toInt(), Character.END_PUNCTUATION.toInt(),
        Character.INITIAL_QUOTE_PUNCTUATION.toInt(), Character.FINAL_QUOTE_PUNCTUATION.toInt(),
        Character.OTHER_PUNCTUATION.toInt(),
    )
}
