package com.heytesla.app.speech

/** 제품과 직접 마이크 시험의 초기 설정. 저장한 호출어는 다음 회차부터 적용한다. */
internal val SpeechCommandPhrases = SpeechCommandPhraseSet("", "프렁크 열어줘")

/** 기존 합성 WAV의 실제 내용. 호출어 없는 제품 기본값과 독립된 대조군이다. */
internal val SpeechTrialPhrases = SpeechCommandPhrases.copy(displayWakeWord = "헤이 테슬라")

internal data class SpeechCommandPhraseSet(
    val displayWakeWord: String,
    val displayCommand: String,
) {
    val normalizedWakeWord = SpeechCommandParser.normalize(displayWakeWord)
    val normalizedCommand = SpeechCommandParser.normalize(displayCommand)
    val displaySentence = if (displayWakeWord.isEmpty()) displayCommand else "$displayWakeWord $displayCommand"
    val normalizedSentence = normalizedWakeWord + normalizedCommand

    /** 호출어가 설정된 경우에만 sherpa에 별도 부스트 구간을 전달한다. */
    val sherpaHotwords = if (displayWakeWord.isEmpty()) displayCommand else "$displayWakeWord/$displayCommand"
    override fun toString() = "SpeechCommandPhraseSet(redacted)"
}
